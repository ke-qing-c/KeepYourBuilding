package com.keepyourbuilding;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;

import java.nio.file.Path;

public interface KybPlatform {
    Path getConfigDir();

    Path getServerRootDir(MinecraftServer server);

    Item getBuildingWandItem();

    void sendToServer(CustomPacketPayload payload);

    void sendToPlayer(ServerPlayer player, CustomPacketPayload payload);

    boolean isClientEnvironment();

    void openMainScreenClient();

    void onWandLeftClickClient(net.minecraft.core.BlockPos pos);

    void onWandRightClickClient(net.minecraft.core.BlockPos clickedPos, net.minecraft.core.Direction face);
}
