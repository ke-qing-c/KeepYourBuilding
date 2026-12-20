package com.keepyourbuilding.neoforge;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.KybPlatform;
import com.keepyourbuilding.item.BuildingWandItem;
import com.keepyourbuilding.network.KybPayloads;
import com.keepyourbuilding.server.KybCommands;
import com.keepyourbuilding.server.KybServerManager;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.nio.file.Path;

@Mod(KybCommon.MOD_ID)
public final class KeepYourBuildingNeoForge {
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(KybCommon.MOD_ID);
    public static final DeferredItem<BuildingWandItem> BUILDING_WAND = ITEMS.registerItem(
            "building_wand",
            BuildingWandItem::new,
            props -> props.stacksTo(1)
    );

    public KeepYourBuildingNeoForge(IEventBus modEventBus) {
        ITEMS.register(modEventBus);
        KybCommon.init(new NeoForgePlatform());

        modEventBus.addListener(this::onBuildCreativeTab);
        modEventBus.addListener(this::onRegisterPayloads);

        NeoForge.EVENT_BUS.addListener((ServerStartedEvent e) -> KybServerManager.onServerStarted(e.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerStoppedEvent e) -> KybServerManager.onServerStopped());
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post e) -> {
            KybServerManager mgr = KybServerManager.get();
            if (mgr != null) mgr.onServerTick();
        });
        NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent e) -> KybCommands.register(e.getDispatcher()));
        NeoForge.EVENT_BUS.addListener(this::onLeftClickBlock);

        if (FMLEnvironment.getDist().isClient()) {
            KeepYourBuildingNeoForgeClient.register(modEventBus);
        }
    }

    private void onBuildCreativeTab(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey() == CreativeModeTabs.TOOLS_AND_UTILITIES) {
            event.accept(BUILDING_WAND);
        }
    }

    private void onRegisterPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1");

        registrar.playToServer(KybPayloads.C2SSaveSchematicPayload.TYPE, KybPayloads.C2SSaveSchematicPayload.STREAM_CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> {
                    if (ctx.player() instanceof ServerPlayer sp && KybServerManager.get() != null) {
                        KybServerManager.get().handleSaveRequest(sp, payload);
                    }
                }));
        registrar.playToServer(KybPayloads.C2SQueryCredentialsPayload.TYPE, KybPayloads.C2SQueryCredentialsPayload.STREAM_CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> {
                    if (ctx.player() instanceof ServerPlayer sp && KybServerManager.get() != null) {
                        KybServerManager.get().handleQueryCredentials(sp, payload);
                    }
                }));
        registrar.playToServer(KybPayloads.C2SRequestPreviewPayload.TYPE, KybPayloads.C2SRequestPreviewPayload.STREAM_CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> {
                    if (ctx.player() instanceof ServerPlayer sp && KybServerManager.get() != null) {
                        KybServerManager.get().handleRequestPreview(sp, payload);
                    }
                }));
        registrar.playToServer(KybPayloads.C2SPlaceSchematicPayload.TYPE, KybPayloads.C2SPlaceSchematicPayload.STREAM_CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> {
                    if (ctx.player() instanceof ServerPlayer sp && KybServerManager.get() != null) {
                        KybServerManager.get().handlePlaceRequest(sp, payload);
                    }
                }));
        registrar.playToServer(KybPayloads.C2SUndoPlacementPayload.TYPE, KybPayloads.C2SUndoPlacementPayload.STREAM_CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> {
                    if (ctx.player() instanceof ServerPlayer sp && KybServerManager.get() != null) {
                        KybServerManager.get().handleUndoRequest(sp, payload);
                    }
                }));

        registrar.playToClient(KybPayloads.S2CCredentialIssuedPayload.TYPE, KybPayloads.S2CCredentialIssuedPayload.STREAM_CODEC,
                (payload, ctx) -> {
                    if (FMLEnvironment.getDist().isClient()) KeepYourBuildingNeoForgeClient.onCredentialIssued(payload);
                });
        registrar.playToClient(KybPayloads.S2CCredentialStatusListPayload.TYPE, KybPayloads.S2CCredentialStatusListPayload.STREAM_CODEC,
                (payload, ctx) -> {
                    if (FMLEnvironment.getDist().isClient()) KeepYourBuildingNeoForgeClient.onCredentialStatusList(payload);
                });
        registrar.playToClient(KybPayloads.S2CPreviewChunkPayload.TYPE, KybPayloads.S2CPreviewChunkPayload.STREAM_CODEC,
                (payload, ctx) -> {
                    if (FMLEnvironment.getDist().isClient()) KeepYourBuildingNeoForgeClient.onPreviewChunk(payload);
                });
        registrar.playToClient(KybPayloads.S2COperationResultPayload.TYPE, KybPayloads.S2COperationResultPayload.STREAM_CODEC,
                (payload, ctx) -> {
                    if (FMLEnvironment.getDist().isClient()) KeepYourBuildingNeoForgeClient.onOperationResult(payload);
                });
    }

    private void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (event.getItemStack().is(BUILDING_WAND.get())) {
            event.setCanceled(true);
            if (event.getLevel().isClientSide() && FMLEnvironment.getDist().isClient()) {
                KeepYourBuildingNeoForgeClient.onWandLeftClick(event.getPos());
            }
        }
    }

    private static final class NeoForgePlatform implements KybPlatform {
        @Override
        public Path getConfigDir() {
            return FMLPaths.CONFIGDIR.get();
        }

        @Override
        public Path getServerRootDir(MinecraftServer server) {
            return server.getServerDirectory();
        }

        @Override
        public Item getBuildingWandItem() {
            return BUILDING_WAND.get();
        }

        @Override
        public void sendToServer(CustomPacketPayload payload) {
            if (isClientEnvironment()) {
                KeepYourBuildingNeoForgeClient.sendToServer(payload);
            }
        }

        @Override
        public void sendToPlayer(ServerPlayer player, CustomPacketPayload payload) {
            PacketDistributor.sendToPlayer(player, payload);
        }

        @Override
        public boolean isClientEnvironment() {
            return FMLEnvironment.getDist().isClient();
        }

        @Override
        public void openMainScreenClient() {
            if (isClientEnvironment()) {
                KeepYourBuildingNeoForgeClient.openMainScreen();
            }
        }

        @Override
        public void onWandLeftClickClient(net.minecraft.core.BlockPos pos) {
            if (isClientEnvironment()) {
                KeepYourBuildingNeoForgeClient.onWandLeftClick(pos);
            }
        }

        @Override
        public void onWandRightClickClient(net.minecraft.core.BlockPos clickedPos, net.minecraft.core.Direction face) {
            if (isClientEnvironment()) {
                KeepYourBuildingNeoForgeClient.onWandRightClick(clickedPos, face);
            }
        }
    }
}
