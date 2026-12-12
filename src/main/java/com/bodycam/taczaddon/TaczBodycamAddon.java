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
import net.neoforged.neoforge.client.event.RenderHandEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

@Mod(TaczBodycamAddon.MOD_ID)
public class TaczBodycamAddon {
    public static final String MOD_ID = "tacz_bodycam_gunplay";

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

    // 1. СЕРВЕРНАЯ И КЛИЕНТСКАЯ БАЛЛИСТИКА: пули вылетают из позиции ствола, а не из глаз
    public static class ServerBallisticsHandler {
        @SubscribeEvent
        public void onEntitySpawn(EntityJoinLevelEvent event) {
            Entity entity = event.getEntity();
            if (!(entity instanceof Projectile projectile)) return;

            Entity owner = projectile.getOwner();
            if (!(owner instanceof LivingEntity shooter)) return;
            if (!isTaczGun(shooter.getMainHandItem())) return;

            // Проверяем, не зажат ли прицел (на сервере проверяем через shift/using или через метод TACZ)
            boolean isAiming = shooter.isUsingItem();
            if (shooter instanceof Player p && p.level().isClientSide) {
                isAiming = isAiming || Minecraft.getInstance().options.keyUse.isDown();
            }

            // При прицеливании пуля летит строго из центра прицела; от бедра — из ствола справа снизу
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

                // Смещение точки спавна пули в дуло оружия (вправо на 0.24 блока, вниз на 0.16, вперед на 0.45)
                Vec3 barrelOffset = right.scale(0.24)
                        .add(localUp.scale(-0.16))
                        .add(look.scale(0.45));

                projectile.setPos(
                        projectile.getX() + barrelOffset.x,
                        projectile.getY() + barrelOffset.y,
                        projectile.getZ() + barrelOffset.z
                );
            }
        }
    }
    // 2. КЛИЕНТСКАЯ ФИЗИКА РУК: оружие снизу правее от центра + инерция "догоняния" камеры
    // Полностью совместимо с Player Animator (меняет только матрицу рендера от 1-го лица)
    public static class ClientWeaponSwayHandler {
        private float lagYaw = 0f;
        private float lagPitch = 0f;
        private float prevYaw = 0f;
        private float prevPitch = 0f;
        private float aimTransition = 0f; // 0 = от бедра (Bodycam stance), 1 = прицеливание (ADS)

        @SubscribeEvent
        public void onRenderHand(RenderHandEvent event) {
            Minecraft mc = Minecraft.getInstance();
            Player player = mc.player;
            if (player == null) return;

            ItemStack mainHand = player.getMainHandItem();
            if (!isTaczGun(mainHand)) {
                lagYaw = 0f;
                lagPitch = 0f;
                aimTransition = 0f;
                return;
            }

            boolean aiming = mc.options.keyUse.isDown() || player.isUsingItem();
            aimTransition = Mth.lerp(0.22f, aimTransition, aiming ? 1.0f : 0.0f);
            float hipfireWeight = 1.0f - aimTransition;

            float pt = event.getPartialTick();
            float currentYaw = player.getViewYRot(pt);
            float currentPitch = player.getViewXRot(pt);

            float dYaw = Mth.wrapDegrees(currentYaw - prevYaw);
            float dPitch = currentPitch - prevPitch;
            prevYaw = currentYaw;
            prevPitch = currentPitch;

            // Тяжелая инерция: когда поворачиваешь камеру, оружие отстает и плавно догоняет
            lagYaw = Mth.lerp(0.11f, lagYaw, Mth.clamp(dYaw * 1.15f, -18.0f, 18.0f));
            lagPitch = Mth.lerp(0.11f, lagPitch, Mth.clamp(dPitch * 1.15f, -15.0f, 15.0f));

            // Живое покачивание при ходьбе и беге от бедра
            double dx = player.getX() - player.xo;
            double dz = player.getZ() - player.zo;
            double speed = Math.sqrt(dx * dx + dz * dz);
            float walkTime = (player.tickCount + pt) * (player.isSprinting() ? 0.56f : 0.36f);

            float walkSwayX = Mth.cos(walkTime) * (float) speed * 0.16f * hipfireWeight;
            float walkSwayY = Math.abs(Mth.sin(walkTime)) * (float) speed * 0.14f * hipfireWeight;

            PoseStack pose = event.getPoseStack();

            // Позиция оружия как в Bodycam: чуть правее (+0.07) и ниже (-0.065) от центра при стрельбе от бедра
            // При нажатии ПКМ (aimTransition -> 1) сдвиг плавно обнуляется, чтобы прицел встал ровно по центру!
            float bodycamOffsetX = 0.07f * hipfireWeight;
            float bodycamOffsetY = -0.065f * hipfireWeight;

            float swayScale = Mth.lerp(aimTransition, 1.0f, 0.15f);

            pose.translate(
                    bodycamOffsetX - walkSwayX - (lagYaw * 0.0055f * swayScale),
                    bodycamOffsetY - walkSwayY + (lagPitch * 0.0055f * swayScale),
                    0.0f
            );

            // Поворот ствола с запаздыванием за камерой + легкий тактический наклон от бедра
            pose.mulPose(Axis.YP.rotationDegrees(-lagYaw * 0.85f * swayScale));
            pose.mulPose(Axis.XP.rotationDegrees(-lagPitch * 0.85f * swayScale));
            pose.mulPose(Axis.ZP.rotationDegrees((-3.5f * hipfireWeight) - (lagYaw * 0.35f * swayScale)));
        }
    }
}
