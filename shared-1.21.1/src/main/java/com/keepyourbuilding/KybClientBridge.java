package com.keepyourbuilding;

import com.keepyourbuilding.network.KybPayloads;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Pure common-side bridge interface for client-only callbacks so common/server classes
 * never reference {@code net.minecraft.client.*} or loader client entrypoints.
 */
public interface KybClientBridge {
    KybClientBridge NOOP = new KybClientBridge() {
        @Override
        public void sendToServer(CustomPacketPayload payload) {
        }

        @Override
        public void openMainScreen() {
        }

        @Override
        public void onWandLeftClick(BlockPos pos) {
        }

        @Override
        public void onWandRightClick(BlockPos clickedPos, Direction face) {
        }

        @Override
        public void onCredentialIssued(KybPayloads.S2CCredentialIssuedPayload payload) {
        }

        @Override
        public void onCredentialStatusList(KybPayloads.S2CCredentialStatusListPayload payload) {
        }

        @Override
        public void onPreviewChunk(KybPayloads.S2CPreviewChunkPayload payload) {
        }

        @Override
        public void onOperationResult(KybPayloads.S2COperationResultPayload payload) {
        }

        @Override
        public void onLockedRegions(KybPayloads.S2CLockedRegionsPayload payload) {
        }
    };

    void sendToServer(CustomPacketPayload payload);

    void openMainScreen();

    void onWandLeftClick(BlockPos pos);

    void onWandRightClick(BlockPos clickedPos, Direction face);

    void onCredentialIssued(KybPayloads.S2CCredentialIssuedPayload payload);

    void onCredentialStatusList(KybPayloads.S2CCredentialStatusListPayload payload);

    void onPreviewChunk(KybPayloads.S2CPreviewChunkPayload payload);

    void onOperationResult(KybPayloads.S2COperationResultPayload payload);

    void onLockedRegions(KybPayloads.S2CLockedRegionsPayload payload);
}
