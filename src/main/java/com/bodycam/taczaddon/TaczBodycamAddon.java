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
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.event.BeforeRenderHandEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

@Mod(TaczBodycamAddon.MOD_ID)
public class TaczBodycamAddon {
    public static final String MOD_ID = "tacz_bodycam_gunplay";

    public static float freeAimYaw = 0f;
    public static float freeAimPitch = 0f;

    public TaczBodycamAddon(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.register(new ServerBallisticsHandler());
        if (FMLEnvironment.dist == Dist.CLIENT) {
            NeoForge.EVENT_BUS.register(new ClientWeaponSwayHandler());
        }
    }

    public static boolean isTaczGun(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id != null && id.getNamespace().equals("tacz");
    }

    public static class ServerBallisticsHandler {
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

            if (shooter instanceof Player p && p.level().isClientSide) {
                isAiming = isAiming || Minecraft.getInstance().options.keyUse.isDown();
                if (!isAiming) {
                    gunYawOffset = freeAimYaw;
                    gunPitchOffset = freeAimPitch;
                }
            }

            if (!isAiming) {
                Vec3 look = shooter.getLookAngle().normalize();
                Vec3 up = new Vec3(0, 1, 0);
                Vec3 right = look.cross(up);
                if (right.lengthSqr() < 1.0E-4) {
                    right = new Vec3(1, 0, 0);
                } else {
                    right = right.normalize();
                }
                Vec3 localUp = right.cross(look).normalize();

                Vec3 barrelOffset = right.scale(0.24)
                        .add(localUp.scale(-0.16))
                        .add(look.scale(0.45));

                projectile.setPos(
                        projectile.getX() + barrelOffset.x,
                        projectile.getY() + barrelOffset.y,
                        projectile.getZ() + barrelOffset.z
                );

                if (Math.abs(gunYawOffset) > 0.1f || Math.abs(gunPitchOffset) > 0.1f) {
                    Vec3 vel = projectile.getDeltaMovement();
                    double speed = vel.length();
                    if (speed > 0.01) {
                        float radYaw = (float) Math.toRadians(-gunYawOffset * 0.65f);
                        float radPitch = (float) Math.toRadians(-gunPitchOffset * 0.65f);
                        Vec3 adjustedDir = look
                                .add(right.scale(Math.sin(radYaw)))
                                .add(localUp.scale(Math.sin(radPitch)))
                                .normalize();
                        projectile.setDeltaMovement(adjustedDir.scale(speed));
                    }
                }
            }
        }
    }
    public static class ClientWeaponSwayHandler {
        private float prevYaw = 0f;
        private float prevPitch = 0f;
        private float aimTransition = 0f;
        private float walkBobTime = 0f;

        // BeforeRenderHandEvent срабатывает ДО рендера моделей TACZ и двигает всю матрицу рук!
        @SubscribeEvent
        public void onBeforeRenderHand(BeforeRenderHandEvent event) {
            Minecraft mc = Minecraft.getInstance();
            Player player = mc.player;
            if (player == null) return;

            ItemStack mainHand = player.getMainHandItem();
            if (!isTaczGun(mainHand)) {
                freeAimYaw = 0f;
                freeAimPitch = 0f;
                aimTransition = 0f;
                return;
            }

            boolean aiming = mc.options.keyUse.isDown() || player.isUsingItem();
            aimTransition = Mth.lerp(aiming ? 0.28f : 0.10f, aimTransition, aiming ? 1.0f : 0.0f);
            float hipfireWeight = 1.0f - aimTransition;

            float pt = event.getPartialTick();
            float currentYaw = player.getViewYRot(pt);
            float currentPitch = player.getViewXRot(pt);

            float dYaw = Mth.wrapDegrees(currentYaw - prevYaw);
            float dPitch = currentPitch - prevPitch;
            prevYaw = currentYaw;
            prevPitch = currentPitch;

            // Свободная зона: руки сильно отстают от поворота камеры (до ±26° по горизонтали, ±20° по вертикали)
            freeAimYaw = Mth.clamp(freeAimYaw + dYaw * 1.25f, -26.0f, 26.0f);
            freeAimPitch = Mth.clamp(freeAimPitch + dPitch * 1.25f, -20.0f, 20.0f);

            // Медленное возвращение ствола к центру экрана
            float returnSpeed = aiming ? 0.35f : 0.028f;
            freeAimYaw = Mth.lerp(returnSpeed, freeAimYaw, 0.0f);
            freeAimPitch = Mth.lerp(returnSpeed, freeAimPitch, 0.0f);

            double dx = player.getX() - player.xo;
            double dz = player.getZ() - player.zo;
            double speed = Math.sqrt(dx * dx + dz * dz);
            walkBobTime += (player.isSprinting() ? 0.18f : 0.11f) * (speed > 0.01 ? 1.0f : 0.25f);

            float swayX = Mth.cos(walkBobTime) * (0.008f + (float) speed * 0.19f) * hipfireWeight;
            float swayY = Math.abs(Mth.sin(walkBobTime)) * (0.007f + (float) speed * 0.16f) * hipfireWeight;

            PoseStack pose = event.getPoseStack();
            float freeScale = Mth.lerp(aimTransition, 1.0f, 0.04f);

            // Позиция оружия снизу правее от центра при стрельбе от бедра (+0.08 вправо, -0.075 вниз)
            pose.translate(
                    (0.08f * hipfireWeight) - swayX - (freeAimYaw * 0.0072f * freeScale),
                    (-0.075f * hipfireWeight) - swayY + (freeAimPitch * 0.0072f * freeScale),
                    0.0f
            );

            // Разворот ствола и рук вслед за углом отставания
            pose.mulPose(Axis.YP.rotationDegrees(-freeAimYaw * 1.15f * freeScale));
            pose.mulPose(Axis.XP.rotationDegrees(-freeAimPitch * 1.15f * freeScale));
            pose.mulPose(Axis.ZP.rotationDegrees((-4.5f * hipfireWeight) - (freeAimYaw * 0.52f * freeScale)));
        }
    }
}
