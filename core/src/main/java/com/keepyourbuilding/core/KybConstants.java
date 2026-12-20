package com.keepyourbuilding.core;

public final class KybConstants {
    public static final String MOD_ID = "keepyourbuilding";
    public static final String MOD_NAME = "KeepYourBuilding";

    public static final int ARCHIVE_MAGIC = 0x4B594231; // "KYB1"
    public static final int ARCHIVE_FORMAT_VERSION = 1;

    public static final int UNDO_MAGIC = 0x4B594255; // "KYBU"
    public static final int UNDO_FORMAT_VERSION = 1;

    public static final String CREDENTIAL_PREFIX = "KYB1:";
    public static final String CREDENTIAL_EXTENSION = ".kybkey";

    public static final int PREVIEW_CHUNK_SIZE = 24 * 1024;
    public static final int MAX_PREVIEW_BYTES = 32 * 1024 * 1024;

    public static final int DEFAULT_MAX_SIZE_X = 128;
    public static final int DEFAULT_MAX_SIZE_Z = 128;
    public static final int DEFAULT_MAX_SIZE_Y = 256;
    public static final int DEFAULT_UNDO_WINDOW_DAYS = 7;
    public static final int DEFAULT_BLOCKS_PER_TICK = 4096;

    public static final long MILLIS_PER_DAY = 24L * 60L * 60L * 1000L;

    private KybConstants() {
    }
}
