package com.keepyourbuilding.client;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.ClientCredentialStore;
import com.keepyourbuilding.network.KybPayloads;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;

import java.io.IOException;
import java.util.List;

public final class KybClientNetwork {
    private KybClientNetwork() {
    }

    public static void requestRefreshAllCredentials() {
        KybClientState.ensureInitialized();
        try {
            KybClientState.credentialStore().reload();
        } catch (IOException e) {
            KybCommon.LOGGER.warn("Failed to reload local credential store", e);
        }
        List<KybPayloads.CredentialCheckEntry> entries = KybClientState.credentialStore().listAll().stream()
                .map(s -> new KybPayloads.CredentialCheckEntry(
                        s.credential().schematicId,
                        s.credential().token,
                        s.credential().signature
                ))
                .toList();
        KybCommon.client().sendToServer(new KybPayloads.C2SQueryCredentialsPayload(entries));
    }

    public static void requestSaveSelection(String name, BlockPos pos1, BlockPos pos2) {
        KybCommon.client().sendToServer(new KybPayloads.C2SSaveSchematicPayload(name, pos1, pos2));
    }

    public static void requestPreview(ClientCredential cred) {
        KybCommon.client().sendToServer(new KybPayloads.C2SRequestPreviewPayload(
                cred.schematicId, cred.token, cred.signature
        ));
    }

    public static void requestPlace(ClientCredential cred, KybClientState.ActivePreview preview) {
        KybCommon.client().sendToServer(new KybPayloads.C2SPlaceSchematicPayload(
                cred.schematicId,
                cred.token,
                cred.signature,
                preview.origin,
                preview.rotation.ordinal(),
                preview.mirror.ordinal(),
                preview.ignoreAir
        ));
    }

    public static void requestUndo(ClientCredential cred) {
        KybCommon.client().sendToServer(new KybPayloads.C2SUndoPlacementPayload(
                cred.schematicId, cred.token, cred.signature
        ));
    }

    public static void requestRevoke(ClientCredential cred) {
        KybCommon.client().sendToServer(new KybPayloads.C2SRevokeSchematicPayload(
                cred.schematicId, cred.token, cred.signature
        ));
    }

    public static void requestFinalize(ClientCredential cred) {
        KybCommon.client().sendToServer(new KybPayloads.C2SFinalizePlacementPayload(
                cred.schematicId, cred.token, cred.signature
        ));
    }

    // ==================== S2C HANDLERS ====================

    public static void handleCredentialIssued(KybPayloads.S2CCredentialIssuedPayload payload) {
        Minecraft.getInstance().execute(() -> {
            KybClientState.ensureInitialized();
            Player player = Minecraft.getInstance().player;
            try {
                ClientCredentialStore.StoredCredential saved =
                        KybClientState.credentialStore().saveEnvelope(payload.encodedEnvelope());
                if (player != null) {
                    player.displayClientMessage(
                            Component.translatable("msg.keepyourbuilding.credential_saved", saved.credential().name)
                                    .withStyle(ChatFormatting.GREEN),
                            false
                    );
                }
                requestRefreshAllCredentials();
            } catch (IOException e) {
                KybCommon.LOGGER.error("Failed to save received credential", e);
                if (player != null) {
                    player.displayClientMessage(
                            Component.literal("Failed to save credential: " + e.getMessage())
                                    .withStyle(ChatFormatting.RED),
                            false
                    );
                }
            }
        });
    }

    public static void handleCredentialStatusList(KybPayloads.S2CCredentialStatusListPayload payload) {
        Minecraft.getInstance().execute(() -> {
            KybClientState.updateServerStatus(payload);
            if (Minecraft.getInstance().screen instanceof KybMainScreen screen) {
                screen.refreshAfterNetwork();
            }
        });
    }

    public static void handlePreviewChunk(KybPayloads.S2CPreviewChunkPayload payload) {
        Minecraft.getInstance().execute(() -> {
            KybClientState.acceptPreviewChunk(payload);
            if (Minecraft.getInstance().screen instanceof KybMainScreen screen) {
                screen.refreshAfterNetwork();
            }
        });
    }

    public static void handleLockedRegions(KybPayloads.S2CLockedRegionsPayload payload) {
        Minecraft.getInstance().execute(() -> {
            KybClientState.updateLockedRegions(payload.dimensionId(), payload.regions());
            if (Minecraft.getInstance().screen instanceof KybMainScreen screen) {
                screen.refreshAfterNetwork();
            }
        });
    }

    public static void handleOperationResult(KybPayloads.S2COperationResultPayload payload) {
        Minecraft.getInstance().execute(() -> {
            Player player = Minecraft.getInstance().player;
            if (player != null) {
                Component msg = (payload.arg2() != null && !payload.arg2().isEmpty())
                        ? Component.translatable(payload.messageKey(), payload.arg1(), payload.arg2())
                        : (payload.arg1() != null && !payload.arg1().isEmpty())
                        ? Component.translatable(payload.messageKey(), payload.arg1())
                        : Component.translatable(payload.messageKey());
                player.displayClientMessage(
                        msg.copy().withStyle(payload.success() ? ChatFormatting.GREEN : ChatFormatting.RED),
                        false
                );
                if (payload.nonVanillaWarning()) {
                    player.displayClientMessage(
                            Component.translatable("gui.keepyourbuilding.non_vanilla_warning")
                                    .withStyle(ChatFormatting.RED, ChatFormatting.BOLD),
                            false
                    );
                }
            }
            if (payload.success()) {
                String k = payload.messageKey();
                if ("msg.keepyourbuilding.save_success".equals(k)) {
                    KybClientState.clearSelection();
                    KybClientState.clearPreview();
                    requestRefreshAllCredentials();
                } else if ("msg.keepyourbuilding.place_complete".equals(k)
                        || "msg.keepyourbuilding.revoke_complete".equals(k)
                        || "msg.keepyourbuilding.revoke_unpack_complete".equals(k)) {
                    KybClientState.clearPreview();
                    requestRefreshAllCredentials();
                } else if ("msg.keepyourbuilding.undo_complete".equals(k)
                        || "msg.keepyourbuilding.finalize_complete".equals(k)) {
                    requestRefreshAllCredentials();
                }
            }
        });
    }
}
