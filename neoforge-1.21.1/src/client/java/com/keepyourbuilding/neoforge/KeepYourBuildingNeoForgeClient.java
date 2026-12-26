package com.keepyourbuilding.neoforge;

import com.keepyourbuilding.KybClientBridge;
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
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

@Mod(value = KybCommon.MOD_ID, dist = Dist.CLIENT)
public final class KeepYourBuildingNeoForgeClient {
    private static KeyMapping openMenuKey;
    private static KeyMapping rotateKey;
    private static KeyMapping mirrorKey;
    private static KeyMapping clearSelectionKey;

    public KeepYourBuildingNeoForgeClient(IEventBus modEventBus) {
        KybCommon.registerClientBridge(new NeoForgeClientBridge());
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
        openMenuKey = new KeyMapping(
                "key.keepyourbuilding.open_menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K,
                "key.categories.keepyourbuilding");
        rotateKey = new KeyMapping(
                "key.keepyourbuilding.rotate_preview", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_BRACKET,
                "key.categories.keepyourbuilding");
        mirrorKey = new KeyMapping(
                "key.keepyourbuilding.mirror_preview", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_LEFT_BRACKET,
                "key.categories.keepyourbuilding");
        clearSelectionKey = new KeyMapping(
                "key.keepyourbuilding.clear_selection", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_DELETE,
                "key.categories.keepyourbuilding");
        event.register(openMenuKey);
        event.register(rotateKey);
        event.register(mirrorKey);
        event.register(clearSelectionKey);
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
        while (clearSelectionKey != null && clearSelectionKey.consumeClick()) {
            KybClientState.clearSelectionOrPreviewWithFeedback();
        }
    }

    private static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        KybWorldRenderer.renderWorld(
                event.getPoseStack(),
                Minecraft.getInstance().renderBuffers().bufferSource(),
                event.getCamera(),
                event.getFrustum()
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

    private static final class NeoForgeClientBridge implements KybClientBridge {
        @Override
        public void sendToServer(CustomPacketPayload payload) {
            PacketDistributor.sendToServer(payload);
        }

        @Override
        public void openMainScreen() {
            KeepYourBuildingNeoForgeClient.openMainScreen();
        }

        @Override
        public void onWandLeftClick(BlockPos pos) {
            KeepYourBuildingNeoForgeClient.onWandLeftClick(pos);
        }

        @Override
        public void onWandRightClick(BlockPos clickedPos, net.minecraft.core.Direction face) {
            KeepYourBuildingNeoForgeClient.onWandRightClick(clickedPos, face);
        }

        @Override
        public void onCredentialIssued(KybPayloads.S2CCredentialIssuedPayload payload) {
            KeepYourBuildingNeoForgeClient.onCredentialIssued(payload);
        }

        @Override
        public void onCredentialStatusList(KybPayloads.S2CCredentialStatusListPayload payload) {
            KeepYourBuildingNeoForgeClient.onCredentialStatusList(payload);
        }

        @Override
        public void onPreviewChunk(KybPayloads.S2CPreviewChunkPayload payload) {
            KeepYourBuildingNeoForgeClient.onPreviewChunk(payload);
        }

        @Override
        public void onOperationResult(KybPayloads.S2COperationResultPayload payload) {
            KeepYourBuildingNeoForgeClient.onOperationResult(payload);
        }

        @Override
        public void onLockedRegions(KybPayloads.S2CLockedRegionsPayload payload) {
            KybClientNetwork.handleLockedRegions(payload);
        }
    }
}
