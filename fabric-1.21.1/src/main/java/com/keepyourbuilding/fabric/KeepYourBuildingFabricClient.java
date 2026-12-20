package com.keepyourbuilding.fabric;

import com.keepyourbuilding.client.KybClientNetwork;
import com.keepyourbuilding.client.KybClientState;
import com.keepyourbuilding.client.KybMainScreen;
import com.keepyourbuilding.client.KybWorldRenderer;
import com.keepyourbuilding.network.KybPayloads;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.lwjgl.glfw.GLFW;

public final class KeepYourBuildingFabricClient implements ClientModInitializer {
    private static KeyMapping openMenuKey;
    private static KeyMapping rotateKey;
    private static KeyMapping mirrorKey;

    @Override
    public void onInitializeClient() {
        KybClientState.ensureInitialized();

        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.keepyourbuilding.open_menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K,
                "key.categories.keepyourbuilding"));
        rotateKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.keepyourbuilding.rotate_preview", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_BRACKET,
                "key.categories.keepyourbuilding"));
        mirrorKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.keepyourbuilding.mirror_preview", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_LEFT_BRACKET,
                "key.categories.keepyourbuilding"));

        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CCredentialIssuedPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleCredentialIssued(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CCredentialStatusListPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleCredentialStatusList(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CPreviewChunkPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handlePreviewChunk(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2COperationResultPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleOperationResult(payload));

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player == null) return;
            while (openMenuKey.consumeClick()) {
                openMainScreen();
            }
            while (rotateKey.consumeClick()) {
                KybClientState.rotateActivePreview();
            }
            while (mirrorKey.consumeClick()) {
                KybClientState.mirrorActivePreview();
            }
        });

        WorldRenderEvents.AFTER_TRANSLUCENT.register(ctx -> {
            PoseStack poseStack = ctx.matrixStack();
            if (poseStack == null) return;
            MultiBufferSource.BufferSource buf = ctx.consumers() instanceof MultiBufferSource.BufferSource bs
                    ? bs
                    : Minecraft.getInstance().renderBuffers().bufferSource();
            KybWorldRenderer.renderWorld(poseStack, buf, ctx.camera(), ctx.frustum());
        });

        HudRenderCallback.EVENT.register((guiGraphics, tickCounter) -> KybWorldRenderer.renderHud(guiGraphics));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) ->
                client.execute(KybClientNetwork::requestRefreshAllCredentials));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
                client.execute(KybClientState::onDisconnect));
    }

    public static void sendToServer(CustomPacketPayload payload) {
        if (ClientPlayNetworking.canSend(payload.type())) {
            ClientPlayNetworking.send(payload);
        }
    }

    public static void openMainScreen() {
        Minecraft.getInstance().setScreen(new KybMainScreen());
    }

    public static void onWandLeftClick(net.minecraft.core.BlockPos pos) {
        KybClientState.onWandLeftClickBlock(pos);
    }

    public static void onWandRightClick(net.minecraft.core.BlockPos pos, net.minecraft.core.Direction face) {
        KybClientState.onWandRightClickBlock(pos, face);
    }
}
