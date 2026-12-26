package com.keepyourbuilding.network;

import com.keepyourbuilding.KybCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

public final class KybPayloads {
    private KybPayloads() {
    }

    public record CredentialCheckEntry(String schematicId, String token, String signature) {
    }

    public record LockedRegionView(
            String schematicId,
            String name,
            String ownerName,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            boolean activeUndo
    ) {
        public boolean intersects(int ax0, int ay0, int az0, int ax1, int ay1, int az1) {
            return minX <= ax1 && maxX >= ax0
                    && minY <= ay1 && maxY >= ay0
                    && minZ <= az1 && maxZ >= az0;
        }
    }

    public record SchematicStatusView(
            String schematicId,
            String name,
            String creatorName,
            String statusCode,
            int sizeX,
            int sizeY,
            int sizeZ,
            boolean hasNonVanillaBlocks,
            int nonVanillaBlockCount,
            boolean hasActiveRevision,
            boolean undoable,
            long undoDeadlineMillis,
            String lastPlacedDimension,
            int lastPlacedX,
            int lastPlacedY,
            int lastPlacedZ,
            boolean canRevoke,
            boolean willUnpackOnRevoke
    ) {
    }

    // ==================== C2S PAYLOADS ====================

    public record C2SSaveSchematicPayload(String name, BlockPos pos1, BlockPos pos2) implements CustomPacketPayload {
        public static final Type<C2SSaveSchematicPayload> TYPE = new Type<>(KybCommon.id("c2s_save_schematic"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SSaveSchematicPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.name, 128);
                            buf.writeBlockPos(msg.pos1);
                            buf.writeBlockPos(msg.pos2);
                        },
                        buf -> new C2SSaveSchematicPayload(buf.readUtf(128), buf.readBlockPos(), buf.readBlockPos())
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record C2SQueryCredentialsPayload(List<CredentialCheckEntry> entries) implements CustomPacketPayload {
        public static final Type<C2SQueryCredentialsPayload> TYPE = new Type<>(KybCommon.id("c2s_query_credentials"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SQueryCredentialsPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            int size = Math.min(msg.entries.size(), 256);
                            buf.writeVarInt(size);
                            for (int i = 0; i < size; i++) {
                                CredentialCheckEntry e = msg.entries.get(i);
                                buf.writeUtf(e.schematicId(), 64);
                                buf.writeUtf(e.token(), 256);
                                buf.writeUtf(e.signature(), 256);
                            }
                        },
                        buf -> {
                            int size = Math.min(buf.readVarInt(), 256);
                            List<CredentialCheckEntry> list = new ArrayList<>(size);
                            for (int i = 0; i < size; i++) {
                                list.add(new CredentialCheckEntry(buf.readUtf(64), buf.readUtf(256), buf.readUtf(256)));
                            }
                            return new C2SQueryCredentialsPayload(list);
                        }
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record C2SRequestPreviewPayload(String schematicId, String token, String signature) implements CustomPacketPayload {
        public static final Type<C2SRequestPreviewPayload> TYPE = new Type<>(KybCommon.id("c2s_request_preview"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SRequestPreviewPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeUtf(msg.token, 256);
                            buf.writeUtf(msg.signature, 256);
                        },
                        buf -> new C2SRequestPreviewPayload(buf.readUtf(64), buf.readUtf(256), buf.readUtf(256))
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record C2SPlaceSchematicPayload(
            String schematicId,
            String token,
            String signature,
            BlockPos origin,
            int rotationOrd,
            int mirrorOrd,
            boolean ignoreAir
    ) implements CustomPacketPayload {
        public static final Type<C2SPlaceSchematicPayload> TYPE = new Type<>(KybCommon.id("c2s_place_schematic"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SPlaceSchematicPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeUtf(msg.token, 256);
                            buf.writeUtf(msg.signature, 256);
                            buf.writeBlockPos(msg.origin);
                            buf.writeByte(msg.rotationOrd);
                            buf.writeByte(msg.mirrorOrd);
                            buf.writeBoolean(msg.ignoreAir);
                        },
                        buf -> new C2SPlaceSchematicPayload(
                                buf.readUtf(64), buf.readUtf(256), buf.readUtf(256),
                                buf.readBlockPos(), buf.readByte(), buf.readByte(), buf.readBoolean()
                        )
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record C2SUndoPlacementPayload(String schematicId, String token, String signature) implements CustomPacketPayload {
        public static final Type<C2SUndoPlacementPayload> TYPE = new Type<>(KybCommon.id("c2s_undo_placement"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SUndoPlacementPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeUtf(msg.token, 256);
                            buf.writeUtf(msg.signature, 256);
                        },
                        buf -> new C2SUndoPlacementPayload(buf.readUtf(64), buf.readUtf(256), buf.readUtf(256))
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record C2SRevokeSchematicPayload(String schematicId, String token, String signature) implements CustomPacketPayload {
        public static final Type<C2SRevokeSchematicPayload> TYPE = new Type<>(KybCommon.id("c2s_revoke_schematic"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SRevokeSchematicPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeUtf(msg.token, 256);
                            buf.writeUtf(msg.signature, 256);
                        },
                        buf -> new C2SRevokeSchematicPayload(buf.readUtf(64), buf.readUtf(256), buf.readUtf(256))
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record C2SFinalizePlacementPayload(String schematicId, String token, String signature) implements CustomPacketPayload {
        public static final Type<C2SFinalizePlacementPayload> TYPE = new Type<>(KybCommon.id("c2s_finalize_placement"));
        public static final StreamCodec<RegistryFriendlyByteBuf, C2SFinalizePlacementPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeUtf(msg.token, 256);
                            buf.writeUtf(msg.signature, 256);
                        },
                        buf -> new C2SFinalizePlacementPayload(buf.readUtf(64), buf.readUtf(256), buf.readUtf(256))
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    // ==================== S2C PAYLOADS ====================

    public record S2CCredentialIssuedPayload(
            String schematicId,
            String name,
            String encodedEnvelope,
            boolean hasNonVanillaBlocks,
            int nonVanillaBlockCount
    ) implements CustomPacketPayload {
        public static final Type<S2CCredentialIssuedPayload> TYPE = new Type<>(KybCommon.id("s2c_credential_issued"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2CCredentialIssuedPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeUtf(msg.name, 128);
                            buf.writeUtf(msg.encodedEnvelope, 4096);
                            buf.writeBoolean(msg.hasNonVanillaBlocks);
                            buf.writeVarInt(msg.nonVanillaBlockCount);
                        },
                        buf -> new S2CCredentialIssuedPayload(
                                buf.readUtf(64), buf.readUtf(128), buf.readUtf(4096),
                                buf.readBoolean(), buf.readVarInt()
                        )
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record S2CCredentialStatusListPayload(
            boolean allowSaving,
            boolean allowPlacing,
            int maxSizeX,
            int maxSizeY,
            int maxSizeZ,
            List<SchematicStatusView> entries
    ) implements CustomPacketPayload {
        public static final Type<S2CCredentialStatusListPayload> TYPE = new Type<>(KybCommon.id("s2c_credential_status"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2CCredentialStatusListPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeBoolean(msg.allowSaving);
                            buf.writeBoolean(msg.allowPlacing);
                            buf.writeVarInt(msg.maxSizeX);
                            buf.writeVarInt(msg.maxSizeY);
                            buf.writeVarInt(msg.maxSizeZ);
                            buf.writeVarInt(msg.entries.size());
                            for (SchematicStatusView v : msg.entries) {
                                buf.writeUtf(v.schematicId(), 64);
                                buf.writeUtf(v.name() == null ? "" : v.name(), 128);
                                buf.writeUtf(v.creatorName() == null ? "" : v.creatorName(), 64);
                                buf.writeUtf(v.statusCode(), 32);
                                buf.writeVarInt(v.sizeX());
                                buf.writeVarInt(v.sizeY());
                                buf.writeVarInt(v.sizeZ());
                                buf.writeBoolean(v.hasNonVanillaBlocks());
                                buf.writeVarInt(v.nonVanillaBlockCount());
                                buf.writeBoolean(v.hasActiveRevision());
                                buf.writeBoolean(v.undoable());
                                buf.writeLong(v.undoDeadlineMillis());
                                buf.writeUtf(v.lastPlacedDimension() == null ? "" : v.lastPlacedDimension(), 128);
                                buf.writeInt(v.lastPlacedX());
                                buf.writeInt(v.lastPlacedY());
                                buf.writeInt(v.lastPlacedZ());
                                buf.writeBoolean(v.canRevoke());
                                buf.writeBoolean(v.willUnpackOnRevoke());
                            }
                        },
                        buf -> {
                            boolean allowSaving = buf.readBoolean();
                            boolean allowPlacing = buf.readBoolean();
                            int maxX = buf.readVarInt();
                            int maxY = buf.readVarInt();
                            int maxZ = buf.readVarInt();
                            int count = Math.min(buf.readVarInt(), 256);
                            List<SchematicStatusView> list = new ArrayList<>(count);
                            for (int i = 0; i < count; i++) {
                                list.add(new SchematicStatusView(
                                        buf.readUtf(64),
                                        buf.readUtf(128),
                                        buf.readUtf(64),
                                        buf.readUtf(32),
                                        buf.readVarInt(),
                                        buf.readVarInt(),
                                        buf.readVarInt(),
                                        buf.readBoolean(),
                                        buf.readVarInt(),
                                        buf.readBoolean(),
                                        buf.readBoolean(),
                                        buf.readLong(),
                                        buf.readUtf(128),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readBoolean(),
                                        buf.readBoolean()
                                ));
                            }
                            return new S2CCredentialStatusListPayload(allowSaving, allowPlacing, maxX, maxY, maxZ, list);
                        }
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record S2CPreviewChunkPayload(
            String schematicId,
            int transferId,
            int chunkIndex,
            int totalChunks,
            byte[] data
    ) implements CustomPacketPayload {
        public static final Type<S2CPreviewChunkPayload> TYPE = new Type<>(KybCommon.id("s2c_preview_chunk"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2CPreviewChunkPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.schematicId, 64);
                            buf.writeInt(msg.transferId);
                            buf.writeVarInt(msg.chunkIndex);
                            buf.writeVarInt(msg.totalChunks);
                            buf.writeByteArray(msg.data);
                        },
                        buf -> new S2CPreviewChunkPayload(
                                buf.readUtf(64),
                                buf.readInt(),
                                buf.readVarInt(),
                                buf.readVarInt(),
                                buf.readByteArray(65536)
                        )
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record S2COperationResultPayload(
            boolean success,
            String messageKey,
            String arg1,
            String arg2,
            boolean nonVanillaWarning
    ) implements CustomPacketPayload {
        public static final Type<S2COperationResultPayload> TYPE = new Type<>(KybCommon.id("s2c_operation_result"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2COperationResultPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeBoolean(msg.success);
                            buf.writeUtf(msg.messageKey, 128);
                            buf.writeUtf(msg.arg1 == null ? "" : msg.arg1, 256);
                            buf.writeUtf(msg.arg2 == null ? "" : msg.arg2, 256);
                            buf.writeBoolean(msg.nonVanillaWarning);
                        },
                        buf -> new S2COperationResultPayload(
                                buf.readBoolean(),
                                buf.readUtf(128),
                                buf.readUtf(256),
                                buf.readUtf(256),
                                buf.readBoolean()
                        )
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record S2CLockedRegionsPayload(String dimensionId, List<LockedRegionView> regions) implements CustomPacketPayload {
        public static final Type<S2CLockedRegionsPayload> TYPE = new Type<>(KybCommon.id("s2c_locked_regions"));
        public static final StreamCodec<RegistryFriendlyByteBuf, S2CLockedRegionsPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, msg) -> {
                            buf.writeUtf(msg.dimensionId == null ? "" : msg.dimensionId, 128);
                            int size = Math.min(msg.regions.size(), 512);
                            buf.writeVarInt(size);
                            for (int i = 0; i < size; i++) {
                                LockedRegionView r = msg.regions.get(i);
                                buf.writeUtf(r.schematicId(), 64);
                                buf.writeUtf(r.name() == null ? "" : r.name(), 128);
                                buf.writeUtf(r.ownerName() == null ? "" : r.ownerName(), 64);
                                buf.writeInt(r.minX());
                                buf.writeInt(r.minY());
                                buf.writeInt(r.minZ());
                                buf.writeInt(r.maxX());
                                buf.writeInt(r.maxY());
                                buf.writeInt(r.maxZ());
                                buf.writeBoolean(r.activeUndo());
                            }
                        },
                        buf -> {
                            String dim = buf.readUtf(128);
                            int size = Math.min(buf.readVarInt(), 512);
                            List<LockedRegionView> list = new ArrayList<>(size);
                            for (int i = 0; i < size; i++) {
                                list.add(new LockedRegionView(
                                        buf.readUtf(64),
                                        buf.readUtf(128),
                                        buf.readUtf(64),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readInt(),
                                        buf.readBoolean()
                                ));
                            }
                            return new S2CLockedRegionsPayload(dim, list);
                        }
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
