package com.keepyourbuilding.neoforge;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.client.KybClientNetwork;
import com.keepyourbuilding.client.KybClientState;
import com.keepyourbuilding.client.KybMainScreen;
import com.keepyourbuilding.client.KybWorldRenderer;
import com.keepyourbuilding.network.KybPayloads;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

public final class KeepYourBuildingNeoForgeClient {
    private static final KeyMapping.Category KEY_CATEGORY = new KeyMapping.Category(KybCommon.id("keepyourbuilding"));
    private static KeyMapping openMenuKey;
    private static KeyMapping rotateKey;
    private static KeyMapping mirrorKey;

    private KeepYourBuildingNeoForgeClient() {
    }

    public static void register(IEventBus modEventBus) {
        KybClientState.ensureInitialized();
        modEventBus.addListener(KeepYourBuildingNeoForgeClient::onRegisterKeys);

        NeoForge.EVENT_BUS.addListener(KeepYourBuildingNeoForgeClient::onClientTick);
        NeoForge.EVENT_BUS.addListener(KeepYourBuildingNeoForgeClient::onRenderLevel);
        NeoForge.EVENT_BUS.addListener(KeepYourBuildingNeoForgeClient::onRenderGui);
        NeoForge.EVENT_BUS.addListener(KeepYourBuildingNeoForgeClient::onMouseScroll);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingIn e) ->
                Minecraft.getInstance().execute(KybClientNetwork::requestRefreshAllCredentials));
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e) ->
                Minecraft.getInstance().execute(KybClientState::onDisconnect));
    }

    private static void onRegisterKeys(RegisterKeyMappingsEvent event) {
        event.registerCategory(KEY_CATEGORY);
        openMenuKey = new KeyMapping(
                "key.keepyourbuilding.open_menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, KEY_CATEGORY);
        rotateKey = new KeyMapping(
                "key.keepyourbuilding.rotate_preview", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_BRACKET, KEY_CATEGORY);
        mirrorKey = new KeyMapping(
                "key.keepyourbuilding.mirror_preview", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_LEFT_BRACKET, KEY_CATEGORY);
        event.register(openMenuKey);
        event.register(rotateKey);
        event.register(mirrorKey);
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        while (openMenuKey != null && openMenuKey.consumeClick()) {
            openMainScreen();
        }
        while (rotateKey != null && rotateKey.consumeClick()) {
            KybClientState.rotateActivePreview();
        }
        while (mirrorKey != null && mirrorKey.consumeClick()) {
            KybClientState.mirrorActivePreview();
        }
    }

    private static void onRenderLevel(RenderLevelStageEvent.AfterTranslucentBlocks event) {
        var camState = event.getLevelRenderState().cameraRenderState;
        KybWorldRenderer.renderWorld(
                event.getPoseStack(),
                Minecraft.getInstance().renderBuffers().bufferSource(),
                camState.pos,
                camState.cullFrustum
        );
    }

    private static void onRenderGui(RenderGuiEvent.Post event) {
        KybWorldRenderer.renderHud(event.getGuiGraphics());
    }

    private static void onMouseScroll(InputEvent.MouseScrollingEvent event) {
        if (KybClientState.onMouseScroll(event.getScrollDeltaY())) {
            event.setCanceled(true);
        }
    }

    public static void sendToServer(CustomPacketPayload payload) {
        ClientPacketDistributor.sendToServer(payload);
    }

    public static void onWandLeftClick(BlockPos pos) {
        KybClientState.onWandLeftClickBlock(pos);
    }

    public static void onWandRightClick(BlockPos pos, net.minecraft.core.Direction face) {
        KybClientState.onWandRightClickBlock(pos, face);
    }

    public static void openMainScreen() {
        Minecraft.getInstance().setScreen(new KybMainScreen());
    }

    public static void onCredentialIssued(KybPayloads.S2CCredentialIssuedPayload payload) {
        KybClientNetwork.handleCredentialIssued(payload);
    }

    public static void onCredentialStatusList(KybPayloads.S2CCredentialStatusListPayload payload) {
        KybClientNetwork.handleCredentialStatusList(payload);
    }

    public static void onPreviewChunk(KybPayloads.S2CPreviewChunkPayload payload) {
        KybClientNetwork.handlePreviewChunk(payload);
    }

    public static void onOperationResult(KybPayloads.S2COperationResultPayload payload) {
        KybClientNetwork.handleOperationResult(payload);
    }
}
