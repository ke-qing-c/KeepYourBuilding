package com.keepyourbuilding;

import com.keepyourbuilding.core.KybConstants;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class KybCommon {
    public static final String MOD_ID = KybConstants.MOD_ID;
    public static final Logger LOGGER = LoggerFactory.getLogger(KybConstants.MOD_NAME);

    private static KybPlatform platform;
    private static volatile KybClientBridge clientBridge = KybClientBridge.NOOP;

    private KybCommon() {
    }

    public static void init(KybPlatform platformImpl) {
        platform = platformImpl;
    }

    public static KybPlatform platform() {
        if (platform == null) {
            throw new IllegalStateException("KybPlatform has not been initialized yet");
        }
        return platform;
    }

    public static void registerClientBridge(KybClientBridge bridge) {
        clientBridge = bridge == null ? KybClientBridge.NOOP : bridge;
    }

    public static KybClientBridge client() {
        return clientBridge;
    }

    public static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath(MOD_ID, path);
    }
}
