package com.bodycam.taczaddon;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Mod(TaczBodycamAddon.MOD_ID)
public class TaczBodycamAddon {
    public static final String MOD_ID = "tacz_bodycam_gunplay";

    // Общее состояние свободного прицела (работает и на клиенте, и на сервере для точной реги пуль)
    public static class AimState {
        public float freeYaw = 0f;
        public float freePitch = 0f;
        public float prevYaw = 0f;
        public float prevPitch = 0f;
        public boolean initialized = false;
    }

    private static final Map<UUID, AimState> AIM_STATES = new ConcurrentHashMap<>();

    // Клиентские переменные для плавной 60+ FPS анимации рук
    public static float clientFreeYaw = 0f;
    public static float clientFreePitch = 0f;
    private static float clientPrevYaw = 0f;
    private static float clientPrevPitch = 0f;
    private static float aimTransition = 0f;
    private static float walkBobTime = 0f;

    public TaczBodycamAddon(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.register(new BallisticsAndTickHandler());
    }

    public static boolean isTaczGun(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id != null && id.getNamespace().equals("tacz");
    }

    public static class BallisticsAndTickHandler {
        // Считаем отставание ствола каждый тик на сервере и клиенте, чтобы сервер точно знал, куда смотрит оружие
        @SubscribeEvent
        public void onPlayerTick(PlayerTickEvent.Post event) {
            Player player = event.getEntity();
            AimState state = AIM_STATES.computeIfAbsent(player.getUUID(), id -> new AimState());

            float yaw = player.getYHeadRot();
            float pitch = player.getXRot();

            if (!state.initialized || !isTaczGun(player.getMainHandItem())) {
                state.prevYaw = yaw;
                state.prevPitch = pitch;
                state.freeYaw = 0f;
                state.freePitch = 0f;
                state.initialized = true;
                return;
            }

            float dYaw = Mth.wrapDegrees(yaw - state.prevYaw);
            float dPitch = pitch - state.prevPitch;
            state.prevYaw = yaw;
            state.prevPitch = pitch;

            boolean aiming = player.isUsingItem();
            if (player.level().isClientSide) {
                aiming = aiming || Minecraft.getInstance().options.keyUse.isDown();
            }

            if (aiming) {
                state.freeYaw = Mth.lerp(0.45f, state.freeYaw, 0f);
                state.freePitch = Mth.lerp(0.45f, state.freePitch, 0f);
            } else {
                // Умеренное запаздывание: максимум ±13° по горизонтали и ±10° по вертикали
                state.freeYaw = Mth.clamp(state.freeYaw + dYaw * 0.72f, -13.0f, 13.0f);
                state.freePitch = Mth.clamp(state.freePitch + dPitch * 0.72f, -10.0f, 10.0f);

                // Упругое возвращение ствола к центру
                state.freeYaw = Mth.lerp(0.18f, state.freeYaw, 0.0f);
                state.freePitch = Mth.lerp(0.18f, state.freePitch, 0.0f);
            }
        }

        // Регистрация выстрела ровно по направлению ствола (работает на сервере и клиенте!)
        @SubscribeEvent
        public void onEntitySpawn(EntityJoinLevelEvent event) {
            Entity entity = event.getEntity();
            if (!(entity instanceof Projectile projectile)) return;

            Entity owner = projectile.getOwner();
            if (!(owner instanceof LivingEntity shooter)) return;
            if (!isTaczGun(shooter.getMainHandItem())) return;

            boolean isAiming = shooter.isUsingItem();
            float gunYawOffset = 0f;
            float gunPitchOffset = 0f;

            if (shooter instanceof Player p) {
                if (p.level().isClientSide) {
                    isAiming = isAiming || Minecraft.getInstance().options.keyUse.isDown();
                    gunYawOffset = clientFreeYaw;
                    gunPitchOffset = clientFreePitch;
                } else {
                    AimState serverState = AIM_STATES.get(p.getUUID());
                    if (serverState != null) {
                        gunYawOffset = serverState.freeYaw;
                        gunPitchOffset = serverState.freePitch;
                    }
                }
            }

            if (!isAiming) {
                // Вычисляем реальный угол ствола (угол взгляда + угол отставания оружия + легкое смещение вправо от бедра)
                float barrelYaw = shooter.getYHeadRot() - gunYawOffset + 1.4f;
                float barrelPitch = shooter.getXRot() - gunPitchOffset - 0.8f;

                Vec3 barrelDir = Vec3.directionFromRotation(barrelPitch, barrelYaw).normalize();
                Vec3 up = new Vec3(0, 1, 0);
                Vec3 right = barrelDir.cross(up);
                if (right.lengthSqr() < 1.0E-4) {
                    right = new Vec3(1, 0, 0);
                } else {
                    right = right.normalize();
                }
                Vec3 localUp = right.cross(barrelDir).normalize();

                // Сдвигаем точку вылета пули в позицию дула (вправо, вниз и вперед)
                Vec3 barrelPos = shooter.getEyePosition()
                        .add(right.scale(0.22))
                        .add(localUp.scale(-0.15))
                        .add(barrelDir.scale(0.55));

                projectile.setPos(barrelPos.x, barrelPos.y, barrelPos.z);

                // Перенаправляем скорость и вектор полета пули строго по линии ствола
                double speed = projectile.getDeltaMovement().length();
                if (speed > 0.01) {
                    projectile.shoot(barrelDir.x, barrelDir.y, barrelDir.z, (float) speed, 0.0f);
                }
            }
        }
    }
    public static void applyWeaponFreeAim(PoseStack pose, Player player, float pt) {
        if (player == null) return;

        ItemStack mainHand = player.getMainHandItem();
        if (!isTaczGun(mainHand)) {
            clientFreeYaw = 0f;
            clientFreePitch = 0f;
            aimTransition = 0f;
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        boolean aiming = mc.options.keyUse.isDown() || player.isUsingItem();
        aimTransition = Mth.lerp(aiming ? 0.30f : 0.14f, aimTransition, aiming ? 1.0f : 0.0f);
        float hipfireWeight = 1.0f - aimTransition;

        float currentYaw = player.getViewYRot(pt);
        float currentPitch = player.getViewXRot(pt);

        float dYaw = Mth.wrapDegrees(currentYaw - clientPrevYaw);
        float dPitch = currentPitch - clientPrevPitch;
        clientPrevYaw = currentYaw;
        clientPrevPitch = currentPitch;

        // Умеренный, контролируемый свободный ход рук (±13° по горизонтали, ±10° по вертикали)
        clientFreeYaw = Mth.clamp(clientFreeYaw + dYaw * 0.72f, -13.0f, 13.0f);
        clientFreePitch = Mth.clamp(clientFreePitch + dPitch * 0.72f, -10.0f, 10.0f);

        // Упругий возврат рук к центру экрана
        float returnSpeed = aiming ? 0.38f : 0.085f;
        clientFreeYaw = Mth.lerp(returnSpeed, clientFreeYaw, 0.0f);
        clientFreePitch = Mth.lerp(returnSpeed, clientFreePitch, 0.0f);

        double dx = player.getX() - player.xo;
        double dz = player.getZ() - player.zo;
        double speed = Math.sqrt(dx * dx + dz * dz);
        walkBobTime += (player.isSprinting() ? 0.16f : 0.10f) * (speed > 0.01 ? 1.0f : 0.25f);

        float swayX = Mth.cos(walkBobTime) * (0.006f + (float) speed * 0.14f) * hipfireWeight;
        float swayY = Math.abs(Mth.sin(walkBobTime)) * (0.005f + (float) speed * 0.12f) * hipfireWeight;

        float freeScale = Mth.lerp(aimTransition, 1.0f, 0.04f);

        // Позиция оружия снизу правее от центра при стрельбе от бедра
        pose.translate(
                (0.068f * hipfireWeight) - swayX - (clientFreeYaw * 0.0055f * freeScale),
                (-0.062f * hipfireWeight) - swayY + (clientFreePitch * 0.0055f * freeScale),
                0.0f
        );

        pose.mulPose(Axis.YP.rotationDegrees(-clientFreeYaw * 0.95f * freeScale));
        pose.mulPose(Axis.XP.rotationDegrees(-clientFreePitch * 0.95f * freeScale));
        pose.mulPose(Axis.ZP.rotationDegrees((-3.8f * hipfireWeight) - (clientFreeYaw * 0.42f * freeScale)));
    }
}
