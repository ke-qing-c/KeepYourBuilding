package com.keepyourbuilding.fabric;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.KybPlatform;
import com.keepyourbuilding.item.BuildingWandItem;
import com.keepyourbuilding.network.KybPayloads;
import com.keepyourbuilding.server.KybCommands;
import com.keepyourbuilding.server.KybServerManager;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;

import java.nio.file.Path;

public final class KeepYourBuildingFabric implements ModInitializer {
    public static Item BUILDING_WAND;

    @Override
    public void onInitialize() {
        ResourceKey<Item> wandKey = ResourceKey.create(Registries.ITEM, KybCommon.id("building_wand"));
        BUILDING_WAND = Registry.register(
                BuiltInRegistries.ITEM,
                wandKey,
                new BuildingWandItem(new Item.Properties().setId(wandKey).stacksTo(1))
        );

        KybCommon.init(new FabricPlatform());

        CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.TOOLS_AND_UTILITIES)
                .register(output -> output.accept(BUILDING_WAND));

        // Register all C2S & S2C payload types
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SSaveSchematicPayload.TYPE, KybPayloads.C2SSaveSchematicPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SQueryCredentialsPayload.TYPE, KybPayloads.C2SQueryCredentialsPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SRequestPreviewPayload.TYPE, KybPayloads.C2SRequestPreviewPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SPlaceSchematicPayload.TYPE, KybPayloads.C2SPlaceSchematicPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SUndoPlacementPayload.TYPE, KybPayloads.C2SUndoPlacementPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SRevokeSchematicPayload.TYPE, KybPayloads.C2SRevokeSchematicPayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(KybPayloads.C2SFinalizePlacementPayload.TYPE, KybPayloads.C2SFinalizePlacementPayload.STREAM_CODEC);

        PayloadTypeRegistry.clientboundPlay().register(KybPayloads.S2CCredentialIssuedPayload.TYPE, KybPayloads.S2CCredentialIssuedPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(KybPayloads.S2CCredentialStatusListPayload.TYPE, KybPayloads.S2CCredentialStatusListPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(KybPayloads.S2CPreviewChunkPayload.TYPE, KybPayloads.S2CPreviewChunkPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(KybPayloads.S2COperationResultPayload.TYPE, KybPayloads.S2COperationResultPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(KybPayloads.S2CLockedRegionsPayload.TYPE, KybPayloads.S2CLockedRegionsPayload.STREAM_CODEC);

        // Register C2S receivers
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SSaveSchematicPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handleSaveRequest(ctx.player(), payload);
                }));
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SQueryCredentialsPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handleQueryCredentials(ctx.player(), payload);
                }));
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SRequestPreviewPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handleRequestPreview(ctx.player(), payload);
                }));
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SPlaceSchematicPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handlePlaceRequest(ctx.player(), payload);
                }));
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SUndoPlacementPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handleUndoRequest(ctx.player(), payload);
                }));
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SRevokeSchematicPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handleRevokeRequest(ctx.player(), payload);
                }));
        ServerPlayNetworking.registerGlobalReceiver(KybPayloads.C2SFinalizePlacementPayload.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> {
                    KybServerManager mgr = KybServerManager.get();
                    if (mgr != null) mgr.handleFinalizeRequest(ctx.player(), payload);
                }));

        // Left-click block with wand sets Pos 1 and prevents breaking
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (player.getItemInHand(hand).is(BUILDING_WAND)) {
                if (world.isClientSide() && KybCommon.platform().isClientEnvironment()) {
                    KybCommon.client().onWandLeftClick(pos);
                }
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        ServerLifecycleEvents.SERVER_STARTED.register(KybServerManager::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> KybServerManager.onServerStopped());
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            KybServerManager mgr = KybServerManager.get();
            if (mgr != null) mgr.onServerTick();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, env) -> KybCommands.register(dispatcher));
    }

    private static final class FabricPlatform implements KybPlatform {
        @Override
        public Path getConfigDir() {
            return FabricLoader.getInstance().getConfigDir();
        }

        @Override
        public Path getServerRootDir(MinecraftServer server) {
            return server.getServerDirectory();
        }

        @Override
        public Item getBuildingWandItem() {
            return BUILDING_WAND;
        }

        @Override
        public void sendToPlayer(ServerPlayer player, CustomPacketPayload payload) {
            ServerPlayNetworking.send(player, payload);
        }

        @Override
        public boolean isClientEnvironment() {
            return FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT;
        }
    }
}
