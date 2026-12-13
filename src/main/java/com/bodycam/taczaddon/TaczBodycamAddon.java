package com.bodycam.taczaddon;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.tacz.guns.api.entity.IGunOperator;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Mod(TaczBodycamAddon.MOD_ID)
public class TaczBodycamAddon {
    public static final String MOD_ID = "tacz_bodycam_gunplay";
    private static final Random RANDOM = new Random();

    private static final float STANCE_YAW_DEG = -1.2f;
    private static final float STANCE_PITCH_DEG = -1.5f;

    public static class AimState {
        public float freeYaw = 0f;
        public float freePitch = 0f;
        public float recoilYaw = 0f;
        public float recoilPitch = 0f;
        public float prevYaw = 0f;
        public float prevPitch = 0f;
        public boolean initialized = false;
    }

    private static final Map<UUID, AimState> AIM_STATES = new ConcurrentHashMap<>();

    public TaczBodycamAddon(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.register(new ServerBallisticsHandler());
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientOnlyHandler.init();
        }
    }

    public static boolean isTaczGun(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id != null && id.getNamespace().equals("tacz");
    }

    public static boolean isReloadingTacz(LivingEntity entity) {
        if (entity == null) return false;
        try {
            IGunOperator op = IGunOperator.fromLivingEntity(entity);
            return op != null && op.getSynReloadState().getStateType().isReloading();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAimingShared(LivingEntity entity) {
        if (entity == null) return false;
        boolean aiming = entity.isUsingItem();
        try {
            IGunOperator op = IGunOperator.fromLivingEntity(entity);
            if (op != null) {
                for (Method m : op.getClass().getMethods()) {
                    if (m.getParameterCount() == 0) {
                        String name = m.getName();
                        if (name.equals("getSynIsAiming") || name.equals("isAiming")) {
                            Object res = m.invoke(op);
                            if (res instanceof Boolean b && b) aiming = true;
                        } else if (name.equals("getSynAimingProgress") || name.equals("getAimingProgress")) {
                            Object res = m.invoke(op);
                            if (res instanceof Float f && f > 0.15f) aiming = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return aiming;
    }

    public static Vec3[] computeBarrelRay(LivingEntity shooter, float yawOffset, float pitchOffset) {
        float barrelYaw = shooter.getYHeadRot() + yawOffset - STANCE_YAW_DEG;
        float barrelPitch = shooter.getXRot() + pitchOffset + STANCE_PITCH_DEG;

        Vec3 barrelDir = Vec3.directionFromRotation(barrelPitch, barrelYaw).normalize();
        Vec3 up = new Vec3(0, 1, 0);
        Vec3 right = barrelDir.cross(up);
        if (right.lengthSqr() < 1.0E-4) {
            right = new Vec3(1, 0, 0);
        } else {
            right = right.normalize();
        }
        Vec3 localUp = right.cross(barrelDir).normalize();

        Vec3 barrelPos = shooter.getEyePosition()
                .add(right.scale(0.09))
                .add(localUp.scale(-0.17))
                .add(barrelDir.scale(0.55));

        return new Vec3[]{barrelPos, barrelDir};
    }

    public static void applyWeaponFreeAim(PoseStack pose, Player player, float pt) {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientOnlyHandler.applyWeaponFreeAim(pose, player, pt);
        }
    }
    public static class ServerBallisticsHandler {
        @SubscribeEvent
        public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event.getEntity() != null) {
                AIM_STATES.remove(event.getEntity().getUUID());
            }
        }

        @SubscribeEvent
        public void onPlayerTick(PlayerTickEvent.Post event) {
            Player player = event.getEntity();
            if (player.level().isClientSide) return;

            AimState state = AIM_STATES.computeIfAbsent(player.getUUID(), id -> new AimState());
            float yaw = player.getYHeadRot();
            float pitch = player.getXRot();

            if (!state.initialized || !isTaczGun(player.getMainHandItem())) {
                state.prevYaw = yaw;
                state.prevPitch = pitch;
                state.freeYaw = 0f;
                state.freePitch = 0f;
                state.recoilYaw = 0f;
                state.recoilPitch = 0f;
                state.initialized = true;
                return;
            }

            float dYaw = Mth.wrapDegrees(yaw - state.prevYaw);
            float dPitch = pitch - state.prevPitch;
            state.prevYaw = yaw;
            state.prevPitch = pitch;

            if (isAimingShared(player)) {
                state.freeYaw = 0f;
                state.freePitch = 0f;
            } else {
                state.freeYaw = Mth.clamp(state.freeYaw - dYaw * 0.72f, -13.0f, 13.0f);
                state.freePitch = Mth.clamp(state.freePitch - dPitch * 0.72f, -10.0f, 10.0f);

                state.freeYaw = Mth.lerp(0.18f, state.freeYaw, 0.0f);
                state.freePitch = Mth.lerp(0.18f, state.freePitch, 0.0f);
            }

            state.recoilYaw = Mth.lerp(0.22f, state.recoilYaw, 0.0f);
            state.recoilPitch = Mth.lerp(0.22f, state.recoilPitch, 0.0f);
        }

        @SubscribeEvent
        public void onEntitySpawn(EntityJoinLevelEvent event) {
            if (event.getLevel().isClientSide) return;

            Entity entity = event.getEntity();
            if (!(entity instanceof Projectile projectile)) return;

            Entity owner = projectile.getOwner();
            if (!(owner instanceof LivingEntity shooter)) return;
            if (!isTaczGun(shooter.getMainHandItem())) return;

            if (isAimingShared(shooter)) return;

            float gunYawOffset = 0f;
            float gunPitchOffset = 0f;

            if (shooter instanceof Player p) {
                AimState serverState = AIM_STATES.get(p.getUUID());
                if (serverState != null) {
                    gunYawOffset = serverState.freeYaw + serverState.recoilYaw;
                    gunPitchOffset = serverState.freePitch + serverState.recoilPitch;

                    serverState.recoilPitch = Mth.clamp(serverState.recoilPitch - (2.4f + RANDOM.nextFloat() * 1.4f), -16.0f, 0.0f);
                    serverState.recoilYaw = Mth.clamp(serverState.recoilYaw + (RANDOM.nextFloat() - 0.5f) * 2.2f, -8.0f, 8.0f);
                }
            }

            Vec3[] ray = computeBarrelRay(shooter, gunYawOffset, gunPitchOffset);
            Vec3 barrelPos = ray[0];
            Vec3 barrelDir = ray[1];

            projectile.setPos(barrelPos.x, barrelPos.y, barrelPos.z);

            double speed = projectile.getDeltaMovement().length();
            if (speed > 0.01) {
                projectile.shoot(barrelDir.x, barrelDir.y, barrelDir.z, (float) speed, 0.0f);
            }
        }
    }
    public static class ClientOnlyHandler {
        private static float clientFreeYaw = 0f;
        private static float clientFreePitch = 0f;
        private static float clientRecoilYaw = 0f;
        private static float clientRecoilPitch = 0f;
        private static float clientRecoilKickZ = 0f;

        private static float clientPrevYaw = 0f;
        private static float clientPrevPitch = 0f;
        private static float aimTransition = 0f;
        private static float dotHideFade = 0f;
        private static long inspectHideUntil = 0L;
        private static float walkBobTime = 0f;

        private static float smoothCrosshairX = -1f;
        private static float smoothCrosshairY = -1f;
        private static boolean taczCrosshairDisabled = false;

        public static void init() {
            forceDisableTaczCrosshairInFile();
            NeoForge.EVENT_BUS.register(new ClientOnlyHandler());
        }

        private static void forceDisableTaczCrosshairInFile() {
            try {
                Path configPath = FMLPaths.CONFIGDIR.get().resolve("tacz").resolve("tacz-client.toml");
                if (Files.exists(configPath)) {
                    String content = Files.readString(configPath, StandardCharsets.UTF_8);
                    String updated = content.replaceAll("(?i)(CrosshairType\\s*=\\s*\")[A-Z_]+(\")", "$1NONE$2");
                    if (!content.equals(updated)) {
                        Files.writeString(configPath, updated, StandardCharsets.UTF_8);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private static boolean isClientAiming(Player player) {
            return isAimingShared(player) || Minecraft.getInstance().options.keyUse.isDown();
        }

        @SubscribeEvent
        public void onClientProjectileSpawn(EntityJoinLevelEvent event) {
            if (!event.getLevel().isClientSide) return;
            if (!(event.getEntity() instanceof Projectile projectile)) return;
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || projectile.getOwner() != mc.player) return;
            if (!isTaczGun(mc.player.getMainHandItem())) return;

            boolean aiming = isClientAiming(mc.player);
            if (aiming) {
                clientRecoilPitch = Mth.clamp(clientRecoilPitch - 0.55f, -4.0f, 0.0f);
                clientRecoilKickZ = Mth.clamp(clientRecoilKickZ + 0.01f, 0.0f, 0.03f);
            } else {
                Vec3[] ray = computeBarrelRay(mc.player, clientFreeYaw + clientRecoilYaw, clientFreePitch + clientRecoilPitch);
                projectile.setPos(ray[0].x, ray[0].y, ray[0].z);
                double speed = projectile.getDeltaMovement().length();
                if (speed > 0.01) {
                    projectile.shoot(ray[1].x, ray[1].y, ray[1].z, (float) speed, 0.0f);
                }

                clientRecoilPitch = Mth.clamp(clientRecoilPitch - (2.4f + RANDOM.nextFloat() * 1.4f), -16.0f, 0.0f);
                clientRecoilYaw = Mth.clamp(clientRecoilYaw + (RANDOM.nextFloat() - 0.5f) * 2.2f, -8.0f, 8.0f);
                clientRecoilKickZ = Mth.clamp(clientRecoilKickZ + 0.032f, 0.0f, 0.09f);
            }
        }

        @SubscribeEvent
        public void onClientTick(ClientTickEvent.Post event) {
            if (taczCrosshairDisabled) return;
            try {
                forceDisableTaczCrosshairInFile();
                Class<?> cfgClass = Class.forName("com.tacz.guns.config.client.RenderConfig");
                Field field = cfgClass.getDeclaredField("CROSSHAIR_TYPE");
                Object configValue = field.get(null);
                Class<?> enumClass = Class.forName("com.tacz.guns.client.renderer.crosshair.CrosshairType");
                Object noneEnum = Enum.valueOf((Class<Enum>) enumClass, "NONE");
                Method setMethod = configValue.getClass().getMethod("set", Object.class);
                setMethod.invoke(configValue, noneEnum);
                taczCrosshairDisabled = true;
            } catch (Throwable ignored) {
                taczCrosshairDisabled = true;
            }
        }

        @SubscribeEvent
        public void onKeyInput(InputEvent.Key event) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.screen != null) return;
            if (!isTaczGun(mc.player.getMainHandItem())) return;

            if (event.getKey() == GLFW.GLFW_KEY_H && event.getAction() == GLFW.GLFW_PRESS) {
                inspectHideUntil = System.currentTimeMillis() + 3600L;
            }
            if (mc.options.keyAttack.isDown() || mc.options.keyUse.isDown()) {
                inspectHideUntil = 0L;
            }
        }

        @SubscribeEvent
        public void onRenderCrosshairPre(RenderGuiLayerEvent.Pre event) {
            ResourceLocation name = event.getName();
            if (name.equals(VanillaGuiLayers.CROSSHAIR)
                    || (name.getNamespace().equals("tacz") && name.getPath().contains("crosshair"))) {
                event.setCanceled(true);
            }
        }
        @SubscribeEvent
        public void onRenderGuiPost(RenderGuiEvent.Post event) {
            Minecraft mc = Minecraft.getInstance();
            Player player = mc.player;
            if (player == null || mc.options.hideGui || !mc.options.getCameraType().isFirstPerson()) return;
            if (!isTaczGun(player.getMainHandItem())) {
                smoothCrosshairX = -1f;
                return;
            }

            boolean reloading = isReloadingTacz(player);
            boolean inspecting = System.currentTimeMillis() < inspectHideUntil;
            boolean sprinting = player.isSprinting();
            boolean shouldHide = sprinting || reloading || inspecting || (aimTransition > 0.5f) || (mc.screen != null);

            dotHideFade = Mth.lerp(0.22f, dotHideFade, shouldHide ? 1.0f : 0.0f);
            float visibility = 1.0f - dotHideFade;
            if (visibility <= 0.03f) return;

            Vec3[] ray = computeBarrelRay(player, clientFreeYaw + clientRecoilYaw, clientFreePitch + clientRecoilPitch);
            Vec3 start = ray[0];
            Vec3 dir = ray[1];
            Vec3 end = start.add(dir.scale(80.0));

            HitResult hit = player.level().clip(new ClipContext(
                    start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player
            ));
            Vec3 targetWorldPos = hit.getLocation();

            Camera cam = mc.gameRenderer.getMainCamera();
            Vec3 camPos = cam.getPosition();
            Vector4f relPos = new Vector4f(
                    (float) (targetWorldPos.x - camPos.x),
                    (float) (targetWorldPos.y - camPos.y),
                    (float) (targetWorldPos.z - camPos.z),
                    1.0f
            );

            Matrix4f viewMatrix = new Matrix4f().rotation(cam.rotation().conjugate());
            relPos.mul(viewMatrix);

            double fov = mc.options.fov().get();
            float aspect = (float) mc.getWindow().getWidth() / Math.max(1f, (float) mc.getWindow().getHeight());
            Matrix4f projMatrix = new Matrix4f().perspective((float) Math.toRadians(fov), aspect, 0.05f, 1000f);
            relPos.mul(projMatrix);

            if (relPos.w <= 0.001f) return;

            float ndcX = relPos.x / relPos.w;
            float ndcY = relPos.y / relPos.w;

            GuiGraphics gui = event.getGuiGraphics();
            int screenW = gui.guiWidth();
            int screenH = gui.guiHeight();

            float targetX = (ndcX + 1.0f) * 0.5f * screenW;
            float targetY = (1.0f - ndcY) * 0.5f * screenH;

            if (smoothCrosshairX < 0f) {
                smoothCrosshairX = targetX;
                smoothCrosshairY = targetY;
            } else {
                smoothCrosshairX = Mth.lerp(0.65f, smoothCrosshairX, targetX);
                smoothCrosshairY = Mth.lerp(0.65f, smoothCrosshairY, targetY);
            }

            int cx = Math.round(smoothCrosshairX);
            int cy = Math.round(smoothCrosshairY);

            int bgAlpha = (int) (visibility * 90f);
            int dotAlpha = (int) (visibility * 195f);

            RenderSystem.enableBlend();
            gui.fill(cx - 1, cy - 1, cx + 2, cy + 2, (bgAlpha << 24));
            gui.fill(cx, cy, cx + 1, cy + 1, (dotAlpha << 24) | 0x00D8D8D8);
        }

        public static void applyWeaponFreeAim(PoseStack pose, Player player, float pt) {
            if (player == null) return;

            ItemStack mainHand = player.getMainHandItem();
            if (!isTaczGun(mainHand)) {
                clientFreeYaw = 0f;
                clientFreePitch = 0f;
                clientRecoilYaw = 0f;
                clientRecoilPitch = 0f;
                clientRecoilKickZ = 0f;
                aimTransition = 0f;
                return;
            }

            boolean aiming = isClientAiming(player);
            aimTransition = Mth.lerp(aiming ? 0.30f : 0.14f, aimTransition, aiming ? 1.0f : 0.0f);
            float hipfireWeight = 1.0f - aimTransition;

            float currentYaw = player.getViewYRot(pt);
            float currentPitch = player.getViewXRot(pt);

            float dYaw = Mth.wrapDegrees(currentYaw - clientPrevYaw);
            float dPitch = currentPitch - clientPrevPitch;
            clientPrevYaw = currentYaw;
            clientPrevPitch = currentPitch;

            clientFreeYaw = Mth.clamp(clientFreeYaw - dYaw * 0.72f, -13.0f, 13.0f);
            clientFreePitch = Mth.clamp(clientFreePitch - dPitch * 0.72f, -10.0f, 10.0f);

            float returnSpeed = aiming ? 0.38f : 0.085f;
            clientFreeYaw = Mth.lerp(returnSpeed, clientFreeYaw, 0.0f);
            clientFreePitch = Mth.lerp(returnSpeed, clientFreePitch, 0.0f);

            clientRecoilYaw = Mth.lerp(0.11f, clientRecoilYaw, 0.0f);
            clientRecoilPitch = Mth.lerp(0.11f, clientRecoilPitch, 0.0f);
            clientRecoilKickZ = Mth.lerp(0.16f, clientRecoilKickZ, 0.0f);

            double dx = player.getX() - player.xo;
            double dz = player.getZ() - player.zo;
            double speed = Math.sqrt(dx * dx + dz * dz);
            walkBobTime += (player.isSprinting() ? 0.16f : 0.10f) * (speed > 0.01 ? 1.0f : 0.25f);

            float swayX = Mth.cos(walkBobTime) * (0.006f + (float) speed * 0.14f) * hipfireWeight;
            float swayY = Math.abs(Mth.sin(walkBobTime)) * (0.005f + (float) speed * 0.12f) * hipfireWeight;

            float freeScale = Mth.lerp(aimTransition, 1.0f, 0.04f);

            float totalYaw = clientFreeYaw + clientRecoilYaw;
            float totalPitch = clientFreePitch + clientRecoilPitch;

            pose.translate(
                    (-0.032f * hipfireWeight) - swayX - (totalYaw * 0.0052f * freeScale),
                    (-0.068f * hipfireWeight) - swayY + (totalPitch * 0.0052f * freeScale) - (clientRecoilPitch * 0.0035f),
                    (-0.085f * hipfireWeight) + clientRecoilKickZ
            );

            pose.mulPose(Axis.YP.rotationDegrees((STANCE_YAW_DEG * hipfireWeight) - (totalYaw * 0.95f * freeScale)));
            pose.mulPose(Axis.XP.rotationDegrees((STANCE_PITCH_DEG * hipfireWeight) - (totalPitch * 1.15f)));
            pose.mulPose(Axis.ZP.rotationDegrees((2.2f * hipfireWeight) - (totalYaw * 0.42f * freeScale)));
        }
    }
}
