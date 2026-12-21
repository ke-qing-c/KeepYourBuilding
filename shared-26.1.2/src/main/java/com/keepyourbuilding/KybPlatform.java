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

    void sendToPlayer(ServerPlayer player, CustomPacketPayload payload);

    boolean isClientEnvironment();
}
