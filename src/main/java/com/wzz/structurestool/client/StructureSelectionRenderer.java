package com.wzz.structurestool.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.wzz.structurestool.Structurestool;
import com.wzz.structurestool.item.StructureToolSaveItem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import static org.lwjgl.opengl.GL11.GL_LEQUAL;
import static org.lwjgl.opengl.GL11.GL_LESS;

@Mod.EventBusSubscriber(modid = Structurestool.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public class StructureSelectionRenderer {

    @SubscribeEvent
    public static void onRenderWorldLast(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || !(player.getMainHandItem().getItem() instanceof StructureToolSaveItem)) return;

        ItemStack stack = player.getMainHandItem();

        if (!stack.hasTag() || stack.getTag() == null
                || !stack.getTag().contains(StructureToolSaveItem.FIRST_POSITION_KEY)
                || !stack.getTag().contains(StructureToolSaveItem.SECOND_POSITION_KEY)) {
            return;
        }

        BlockPos firstPos = BlockPos.of(stack.getTag().getLong(StructureToolSaveItem.FIRST_POSITION_KEY));
        BlockPos secondPos = BlockPos.of(stack.getTag().getLong(StructureToolSaveItem.SECOND_POSITION_KEY));
        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource bufferSource = mc.renderBuffers().bufferSource();
        poseStack.pushPose();
        Vec3 cameraPos = mc.gameRenderer.getMainCamera().getPosition();
        poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
        RenderSystem.depthFunc(GL_LEQUAL);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        renderSelectionBox(firstPos, secondPos, poseStack, bufferSource,
                stack.getTag().contains(StructureToolSaveItem.READY_TO_SAVE_KEY));
        RenderSystem.depthFunc(GL_LESS);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        poseStack.popPose();
        bufferSource.endBatch();
    }

    public static void renderSelectionBox(BlockPos firstPos, BlockPos secondPos, PoseStack matrixStack,
                                          MultiBufferSource bufferSource, boolean readyToSave) {
        if (firstPos == null || secondPos == null) return;
        float minX = Math.min(firstPos.getX(), secondPos.getX());
        float maxX = Math.max(firstPos.getX(), secondPos.getX()) + 1;
        float minY = Math.min(firstPos.getY(), secondPos.getY());
        float maxY = Math.max(firstPos.getY(), secondPos.getY()) + 1;
        float minZ = Math.min(firstPos.getZ(), secondPos.getZ());
        float maxZ = Math.max(firstPos.getZ(), secondPos.getZ()) + 1;
        float r = 1.0F;
        float g = readyToSave ? 0.0F : 1.0F;
        float b = 0.0F;
        float alpha = 1.0F;
        VertexConsumer vertexConsumer = bufferSource.getBuffer(RenderType.LINES);
        RenderSystem.disableDepthTest();
        LevelRenderer.renderLineBox(matrixStack, vertexConsumer,
                minX, minY, minZ, maxX, maxY, maxZ,
                r, g, b, alpha);
        RenderSystem.enableDepthTest();
    }
}
