package com.keepyourbuilding.fabric;

import com.keepyourbuilding.KybClientBridge;
import com.keepyourbuilding.KybCommon;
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
    private static KeyMapping clearSelectionKey;

    @Override
    public void onInitializeClient() {
        KybCommon.registerClientBridge(new FabricClientBridge());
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
        clearSelectionKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.keepyourbuilding.clear_selection", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_DELETE,
                "key.categories.keepyourbuilding"));

        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CCredentialIssuedPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleCredentialIssued(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CCredentialStatusListPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleCredentialStatusList(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CPreviewChunkPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handlePreviewChunk(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2COperationResultPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleOperationResult(payload));
        ClientPlayNetworking.registerGlobalReceiver(KybPayloads.S2CLockedRegionsPayload.TYPE,
                (payload, ctx) -> KybClientNetwork.handleLockedRegions(payload));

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
            while (clearSelectionKey.consumeClick()) {
                KybClientState.clearSelectionOrPreviewWithFeedback();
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

    private static final class FabricClientBridge implements KybClientBridge {
        @Override
        public void sendToServer(CustomPacketPayload payload) {
            KeepYourBuildingFabricClient.sendToServer(payload);
        }

        @Override
        public void openMainScreen() {
            KeepYourBuildingFabricClient.openMainScreen();
        }

        @Override
        public void onWandLeftClick(net.minecraft.core.BlockPos pos) {
            KeepYourBuildingFabricClient.onWandLeftClick(pos);
        }

        @Override
        public void onWandRightClick(net.minecraft.core.BlockPos clickedPos, net.minecraft.core.Direction face) {
            KeepYourBuildingFabricClient.onWandRightClick(clickedPos, face);
        }

        @Override
        public void onCredentialIssued(KybPayloads.S2CCredentialIssuedPayload payload) {
            KybClientNetwork.handleCredentialIssued(payload);
        }

        @Override
        public void onCredentialStatusList(KybPayloads.S2CCredentialStatusListPayload payload) {
            KybClientNetwork.handleCredentialStatusList(payload);
        }

        @Override
        public void onPreviewChunk(KybPayloads.S2CPreviewChunkPayload payload) {
            KybClientNetwork.handlePreviewChunk(payload);
        }

        @Override
        public void onOperationResult(KybPayloads.S2COperationResultPayload payload) {
            KybClientNetwork.handleOperationResult(payload);
        }

        @Override
        public void onLockedRegions(KybPayloads.S2CLockedRegionsPayload payload) {
            KybClientNetwork.handleLockedRegions(payload);
        }
    }
}
