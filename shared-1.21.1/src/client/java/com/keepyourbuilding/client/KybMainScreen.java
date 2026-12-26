package com.keepyourbuilding.client;

import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.ClientCredentialStore;
import com.keepyourbuilding.network.KybPayloads;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;

/**
 * Unified 2-tab management GUI for KeepYourBuilding:
 * - Tab 0: Save current selection (with real-time red non-vanilla block warning)
 * - Tab 1: My Credentials & Placement (scrollable .kybkey list, import/export/open folder,
 *          3D hologram preview controls, double-confirmation Place, and 7-day Undo)
 */
public class KybMainScreen extends Screen {
    private enum ModalMode {
        NONE,
        IMPORT_KEY,
        CONFIRM_PLACE,
        CONFIRM_UNDO,
        CONFIRM_REVOKE,
        CONFIRM_FINALIZE,
        CONFIRM_DELETE_LOCAL
    }

    private int activeTab = 1; // Default to credentials if no complete selection, else Save tab
    private ModalMode modalMode = ModalMode.NONE;

    private EditBox saveNameBox;
    private EditBox importKeyBox;
    private Component modalFeedback;
    private boolean modalFeedbackError;

    private int scrollOffset = 0;
    private String selectedSchematicId;

    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;

    public KybMainScreen() {
        super(Component.translatable("gui.keepyourbuilding.title"));
        KybClientState.ensureInitialized();
        this.activeTab = KybClientState.hasCompleteSelection() && KybClientState.activePreview() == null ? 0 : 1;
        if (KybClientState.activePreview() != null) {
            this.selectedSchematicId = KybClientState.activePreview().schematicId;
        }
    }

    @Override
    protected void init() {
        super.init();
        this.panelW = Math.min(480, this.width - 24);
        this.panelH = Math.min(290, this.height - 24);
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = (this.height - this.panelH) / 2;

        KybClientNetwork.requestRefreshAllCredentials();
        rebuildLayout();
    }

    private int credentialsListWidth() {
        return Math.max(130, ((panelW - 26) * 42) / 100);
    }

    public void refreshAfterNetwork() {
        rebuildLayout();
    }

    private void rebuildLayout() {
        clearWidgets();
        if (modalMode != ModalMode.NONE) {
            buildModalWidgets();
            return;
        }

        // Tab buttons
        int tabW = (panelW - 24) / 2;
        Button tabSave = Button.builder(Component.translatable("gui.keepyourbuilding.tab.save"), b -> {
            activeTab = 0;
            rebuildLayout();
        }).bounds(panelX + 10, panelY + 24, tabW, 20).build();
        tabSave.active = activeTab != 0;
        addRenderableWidget(tabSave);

        Button tabCreds = Button.builder(Component.translatable("gui.keepyourbuilding.tab.credentials"), b -> {
            activeTab = 1;
            KybClientNetwork.requestRefreshAllCredentials();
            rebuildLayout();
        }).bounds(panelX + 14 + tabW, panelY + 24, tabW, 20).build();
        tabCreds.active = activeTab != 1;
        addRenderableWidget(tabCreds);

        if (activeTab == 0) {
            buildSaveTabWidgets();
        } else {
            buildCredentialsTabWidgets();
        }
    }

    private void buildSaveTabWidgets() {
        int contentX = panelX + 14;
        int contentW = panelW - 28;
        int y = panelY + 135;

        String prevText = saveNameBox != null ? saveNameBox.getValue() : "";
        saveNameBox = new EditBox(this.font, contentX, y, contentW, 20, Component.translatable("gui.keepyourbuilding.building_name"));
        saveNameBox.setMaxLength(64);
        saveNameBox.setHint(Component.translatable("gui.keepyourbuilding.building_name"));
        saveNameBox.setValue(prevText);
        addRenderableWidget(saveNameBox);

        int btnY = y + 28;
        boolean canSave = KybClientState.serverAllowSaving()
                && KybClientState.hasCompleteSelection()
                && KybClientState.isSelectionWithinLimits()
                && KybClientState.findOverlappingLockedRegion() == null;

        Button saveBtn = Button.builder(Component.translatable("gui.keepyourbuilding.btn.save"), b -> {
            if (KybClientState.hasCompleteSelection()) {
                String name = saveNameBox.getValue().trim();
                if (name.isEmpty()) {
                    name = "Building-" + (System.currentTimeMillis() % 10000);
                }
                KybClientNetwork.requestSaveSelection(name, KybClientState.pos1(), KybClientState.pos2());
                activeTab = 1;
                rebuildLayout();
            }
        }).bounds(contentX, btnY, (contentW * 2) / 3 - 4, 20).build();
        saveBtn.active = canSave;
        addRenderableWidget(saveBtn);

        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.clear_selection"), b -> {
            KybClientState.clearSelection();
            rebuildLayout();
        }).bounds(contentX + (contentW * 2) / 3 + 2, btnY, contentW / 3 - 2, 20).build());

        // Quick set Pos1 / Pos2 at player feet
        int utilY = btnY + 28;
        int half = (contentW - 6) / 2;
        addRenderableWidget(Button.builder(Component.literal("Pos1 -> 脚下 / Feet"), b -> {
            if (minecraft != null && minecraft.player != null) {
                KybClientState.setPos1(minecraft.player.blockPosition());
                rebuildLayout();
            }
        }).bounds(contentX, utilY, half, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Pos2 -> 脚下 / Feet"), b -> {
            if (minecraft != null && minecraft.player != null) {
                KybClientState.setPos2(minecraft.player.blockPosition());
                rebuildLayout();
            }
        }).bounds(contentX + half + 6, utilY, half, 20).build());
    }

    private void buildCredentialsTabWidgets() {
        List<ClientCredentialStore.StoredCredential> creds = KybClientState.credentialStore().listAll();
        if (selectedSchematicId == null && !creds.isEmpty()) {
            selectedSchematicId = creds.get(0).credential().schematicId;
        } else if (selectedSchematicId != null
                && creds.stream().noneMatch(c -> c.credential().schematicId.equals(selectedSchematicId))) {
            selectedSchematicId = creds.isEmpty() ? null : creds.get(0).credential().schematicId;
        }

        // Top toolbar
        int barY = panelY + 50;
        int bx = panelX + 10;
        int toolW = (panelW - 26) / 3;
        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.import"), b -> {
            modalMode = ModalMode.IMPORT_KEY;
            modalFeedback = null;
            rebuildLayout();
        }).bounds(bx, barY, toolW, 18).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.open_folder"), b -> {
            Util.getPlatform().openPath(KybClientState.credentialStore().credentialsDir());
        }).bounds(bx + toolW + 3, barY, toolW, 18).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.refresh"), b -> {
            KybClientNetwork.requestRefreshAllCredentials();
        }).bounds(bx + (toolW + 3) * 2, barY, toolW, 18).build());

        // Scrollable list on left column (42% width so right detail panel fits full 32-char ID cleanly)
        int listX = panelX + 10;
        int listY = panelY + 72;
        int listW = credentialsListWidth();
        int rowH = 22;
        int visibleRows = Math.max(3, (panelH - 96) / rowH);

        int maxScroll = Math.max(0, creds.size() - visibleRows);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));

        for (int i = 0; i < visibleRows; i++) {
            int idx = scrollOffset + i;
            if (idx >= creds.size()) break;
            ClientCredentialStore.StoredCredential item = creds.get(idx);
            ClientCredential c = item.credential();
            boolean isSel = c.schematicId.equals(selectedSchematicId);
            KybPayloads.SchematicStatusView st = KybClientState.statusFor(c.schematicId);

            String badge = statusShortTag(st);
            String label = (isSel ? "> " : "") + truncate(c.name, 12) + " [" + badge + "]";
            Button rowBtn = Button.builder(Component.literal(label), b -> {
                selectedSchematicId = c.schematicId;
                rebuildLayout();
            }).bounds(listX, listY + i * rowH, listW, 19).build();
            rowBtn.active = !isSel;
            addRenderableWidget(rowBtn);
        }

        // Scroll arrows if needed
        if (creds.size() > visibleRows) {
            int scrollY = Math.min(panelY + panelH - 20, listY + visibleRows * rowH + 1);
            Button up = Button.builder(Component.literal("▲"), b -> {
                scrollOffset = Math.max(0, scrollOffset - 1);
                rebuildLayout();
            }).bounds(listX, scrollY, listW / 2 - 2, 16).build();
            up.active = scrollOffset > 0;
            addRenderableWidget(up);

            Button down = Button.builder(Component.literal("▼"), b -> {
                scrollOffset = Math.min(maxScroll, scrollOffset + 1);
                rebuildLayout();
            }).bounds(listX + listW / 2 + 2, scrollY, listW / 2 - 2, 16).build();
            down.active = scrollOffset < maxScroll;
            addRenderableWidget(down);
        }

        // Right detail & placement control panel
        ClientCredentialStore.StoredCredential selected = selectedSchematicId == null
                ? null
                : KybClientState.credentialStore().findBySchematicId(selectedSchematicId).orElse(null);
        if (selected == null) return;

        int rx = listX + listW + 8;
        int rw = panelW - 20 - listW - 8;
        KybPayloads.SchematicStatusView st = KybClientState.statusFor(selected.credential().schematicId);
        boolean isUnused = st != null && "UNUSED".equals(st.statusCode());
        boolean isUndoable = st != null && st.undoable();

        boolean compact = panelH < 265;
        int stepH = compact ? 18 : 20;
        int btnH = compact ? 16 : 18;
        int ay = panelY + (compact ? 116 : 124);
        int bGap = 2;
        int w1 = (rw - bGap * 2) / 3;
        int w3 = rw - w1 * 2 - bGap * 2;
        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.export"), b -> {
            if (minecraft != null) {
                minecraft.keyboardHandler.setClipboard(selected.envelope());
                if (minecraft.player != null) {
                    minecraft.player.displayClientMessage(
                            Component.translatable("gui.keepyourbuilding.export.copied", selected.credential().name)
                                    .withStyle(ChatFormatting.GREEN),
                            false
                    );
                }
            }
        }).bounds(rx, ay, w1, btnH).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.copy_id"), b -> {
            if (minecraft != null) {
                minecraft.keyboardHandler.setClipboard(selected.credential().schematicId);
                if (minecraft.player != null) {
                    minecraft.player.displayClientMessage(
                            Component.translatable("gui.keepyourbuilding.id.copied", selected.credential().schematicId)
                                    .withStyle(ChatFormatting.AQUA),
                            false
                    );
                }
            }
        }).bounds(rx + w1 + bGap, ay, w1, btnH).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.delete_local"), b -> {
            modalMode = ModalMode.CONFIRM_DELETE_LOCAL;
            rebuildLayout();
        }).bounds(rx + (w1 + bGap) * 2, ay, w3, btnH).build());

        ay += stepH;
        KybClientState.ActivePreview preview = KybClientState.activePreview();
        boolean previewMatches = preview != null && preview.schematicId.equals(selected.credential().schematicId);
        if (!previewMatches) {
            Button loadPrev = Button.builder(Component.translatable("gui.keepyourbuilding.btn.load_preview"), b -> {
                KybClientNetwork.requestPreview(selected.credential());
            }).bounds(rx, ay, rw, btnH + 2).build();
            loadPrev.active = st != null
                    && !"INVALID".equals(st.statusCode())
                    && !"NOT_FOUND".equals(st.statusCode())
                    && !"REVOKED".equals(st.statusCode());
            addRenderableWidget(loadPrev);
        } else {
            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.clear_preview"), b -> {
                KybClientState.clearPreview();
                rebuildLayout();
            }).bounds(rx, ay, rw, btnH).build());

            ay += stepH;
            addRenderableWidget(Button.builder(
                    Component.translatable("gui.keepyourbuilding.btn.rotate", preview.rotation.degrees()),
                    b -> {
                        KybClientState.rotateActivePreview();
                        rebuildLayout();
                    }).bounds(rx, ay, rw / 2 - 2, btnH).build());

            addRenderableWidget(Button.builder(
                    Component.translatable("gui.keepyourbuilding.btn.mirror", KybWorldRenderer.mirrorDisplayName(preview.mirror)),
                    b -> {
                        KybClientState.mirrorActivePreview();
                        rebuildLayout();
                    }).bounds(rx + rw / 2 + 2, ay, rw / 2 - 2, btnH).build());

            ay += stepH;
            addRenderableWidget(Button.builder(
                    Component.translatable(preview.ignoreAir
                            ? "gui.keepyourbuilding.btn.ignore_air_on"
                            : "gui.keepyourbuilding.btn.ignore_air_off"),
                    b -> {
                        preview.ignoreAir = !preview.ignoreAir;
                        rebuildLayout();
                    }).bounds(rx, ay, rw / 2 - 2, btnH).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.move_here"), b -> {
                if (minecraft != null && minecraft.player != null) {
                    preview.origin = minecraft.player.blockPosition();
                    rebuildLayout();
                }
            }).bounds(rx + rw / 2 + 2, ay, rw / 2 - 2, btnH).build());

            ay += stepH;
            int nudgeW = (rw - 10) / 6;
            addRenderableWidget(Button.builder(Component.literal("-X"), b -> nudgePreview(-1, 0, 0)).bounds(rx, ay, nudgeW, 15).build());
            addRenderableWidget(Button.builder(Component.literal("+X"), b -> nudgePreview(1, 0, 0)).bounds(rx + (nudgeW + 2), ay, nudgeW, 15).build());
            addRenderableWidget(Button.builder(Component.literal("-Y"), b -> nudgePreview(0, -1, 0)).bounds(rx + (nudgeW + 2) * 2, ay, nudgeW, 15).build());
            addRenderableWidget(Button.builder(Component.literal("+Y"), b -> nudgePreview(0, 1, 0)).bounds(rx + (nudgeW + 2) * 3, ay, nudgeW, 15).build());
            addRenderableWidget(Button.builder(Component.literal("-Z"), b -> nudgePreview(0, 0, -1)).bounds(rx + (nudgeW + 2) * 4, ay, nudgeW, 15).build());
            addRenderableWidget(Button.builder(Component.literal("+Z"), b -> nudgePreview(0, 0, 1)).bounds(rx + (nudgeW + 2) * 5, ay, nudgeW, 15).build());
        }

        int bottomY = panelY + panelH - 24;
        if (isUndoable) {
            int halfRw = rw / 2 - 2;
            String rem = KybClientState.formatRemainingTime(st.undoDeadlineMillis());
            addRenderableWidget(Button.builder(
                    Component.translatable("gui.keepyourbuilding.btn.undo").append(" (" + rem + ")"),
                    b -> {
                        modalMode = ModalMode.CONFIRM_UNDO;
                        rebuildLayout();
                    }).bounds(rx, bottomY, halfRw, 18).build());
            addRenderableWidget(Button.builder(
                    Component.translatable("gui.keepyourbuilding.btn.finalize"),
                    b -> {
                        modalMode = ModalMode.CONFIRM_FINALIZE;
                        rebuildLayout();
                    }).bounds(rx + halfRw + 4, bottomY, rw - halfRw - 4, 18).build());
        } else if (isUnused && st.canRevoke()) {
            int halfRw = rw / 2 - 2;
            Button placeBtn = Button.builder(Component.translatable("gui.keepyourbuilding.btn.place"), b -> {
                modalMode = ModalMode.CONFIRM_PLACE;
                rebuildLayout();
            }).bounds(rx, bottomY, halfRw, 18).build();
            placeBtn.active = KybClientState.serverAllowPlacing() && previewMatches;
            addRenderableWidget(placeBtn);

            Component revokeLabel = Component.translatable(st.willUnpackOnRevoke()
                    ? "gui.keepyourbuilding.btn.revoke_unpack"
                    : "gui.keepyourbuilding.btn.revoke");
            addRenderableWidget(Button.builder(revokeLabel, b -> {
                modalMode = ModalMode.CONFIRM_REVOKE;
                rebuildLayout();
            }).bounds(rx + halfRw + 4, bottomY, rw - halfRw - 4, 18).build());
        } else {
            Button placeBtn = Button.builder(Component.translatable("gui.keepyourbuilding.btn.place"), b -> {
                modalMode = ModalMode.CONFIRM_PLACE;
                rebuildLayout();
            }).bounds(rx, bottomY, rw, 18).build();
            placeBtn.active = KybClientState.serverAllowPlacing() && isUnused && previewMatches;
            addRenderableWidget(placeBtn);
        }
    }

    private void nudgePreview(int dx, int dy, int dz) {
        KybClientState.ActivePreview preview = KybClientState.activePreview();
        if (preview != null) {
            int mul = Screen.hasShiftDown() ? 10 : 1;
            preview.origin = preview.origin.offset(dx * mul, dy * mul, dz * mul);
            rebuildLayout();
        }
    }

    private void buildModalWidgets() {
        int mw = Math.min(360, this.width - 40);
        int mh = 150;
        int mx = (this.width - mw) / 2;
        int my = (this.height - mh) / 2;

        if (modalMode == ModalMode.IMPORT_KEY) {
            importKeyBox = new EditBox(this.font, mx + 14, my + 56, mw - 28, 20, Component.literal("KYB1:..."));
            importKeyBox.setMaxLength(4096);
            if (minecraft != null) {
                String clip = minecraft.keyboardHandler.getClipboard();
                if (clip != null && clip.trim().startsWith("KYB1:")) {
                    importKeyBox.setValue(clip.trim());
                }
            }
            addRenderableWidget(importKeyBox);

            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.confirm"), b -> {
                try {
                    ClientCredentialStore.StoredCredential stored =
                            KybClientState.credentialStore().saveEnvelope(importKeyBox.getValue());
                    selectedSchematicId = stored.credential().schematicId;
                    modalMode = ModalMode.NONE;
                    modalFeedback = null;
                    KybClientNetwork.requestRefreshAllCredentials();
                    if (minecraft != null && minecraft.player != null) {
                        minecraft.player.displayClientMessage(
                                Component.translatable("gui.keepyourbuilding.import.success", stored.credential().name)
                                        .withStyle(ChatFormatting.GREEN),
                                false
                        );
                    }
                    rebuildLayout();
                } catch (Exception e) {
                    modalFeedback = Component.translatable("gui.keepyourbuilding.import.failed", e.getMessage());
                    modalFeedbackError = true;
                }
            }).bounds(mx + 14, my + mh - 30, (mw - 34) / 2, 20).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.cancel"), b -> {
                modalMode = ModalMode.NONE;
                modalFeedback = null;
                rebuildLayout();
            }).bounds(mx + 20 + (mw - 34) / 2, my + mh - 30, (mw - 34) / 2, 20).build());
        } else if (modalMode == ModalMode.CONFIRM_PLACE || modalMode == ModalMode.CONFIRM_UNDO
                || modalMode == ModalMode.CONFIRM_REVOKE || modalMode == ModalMode.CONFIRM_FINALIZE) {
            ModalMode modeSnapshot = modalMode;
            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.confirm"), b -> {
                ClientCredentialStore.StoredCredential sel = selectedSchematicId == null
                        ? null
                        : KybClientState.credentialStore().findBySchematicId(selectedSchematicId).orElse(null);
                if (sel != null) {
                    if (modeSnapshot == ModalMode.CONFIRM_PLACE && KybClientState.activePreview() != null) {
                        KybClientNetwork.requestPlace(sel.credential(), KybClientState.activePreview());
                    } else if (modeSnapshot == ModalMode.CONFIRM_UNDO) {
                        KybClientNetwork.requestUndo(sel.credential());
                    } else if (modeSnapshot == ModalMode.CONFIRM_REVOKE) {
                        KybClientNetwork.requestRevoke(sel.credential());
                    } else if (modeSnapshot == ModalMode.CONFIRM_FINALIZE) {
                        KybClientNetwork.requestFinalize(sel.credential());
                    }
                }
                modalMode = ModalMode.NONE;
                onClose();
            }).bounds(mx + 14, my + mh - 30, (mw - 34) / 2, 20).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.cancel"), b -> {
                modalMode = ModalMode.NONE;
                rebuildLayout();
            }).bounds(mx + 20 + (mw - 34) / 2, my + mh - 30, (mw - 34) / 2, 20).build());
        } else if (modalMode == ModalMode.CONFIRM_DELETE_LOCAL) {
            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.confirm"), b -> {
                if (selectedSchematicId != null) {
                    try {
                        KybClientState.credentialStore().deleteLocal(selectedSchematicId);
                        if (KybClientState.activePreview() != null
                                && KybClientState.activePreview().schematicId.equals(selectedSchematicId)) {
                            KybClientState.clearPreview();
                        }
                        selectedSchematicId = null;
                        KybClientNetwork.requestRefreshAllCredentials();
                    } catch (IOException ignored) {
                    }
                }
                modalMode = ModalMode.NONE;
                rebuildLayout();
            }).bounds(mx + 14, my + mh - 30, (mw - 34) / 2, 20).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.keepyourbuilding.btn.cancel"), b -> {
                modalMode = ModalMode.NONE;
                rebuildLayout();
            }).bounds(mx + 20 + (mw - 34) / 2, my + mh - 30, (mw - 34) / 2, 20).build());
        }
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.renderBackground(graphics, mouseX, mouseY, partialTick);
        if (modalMode != ModalMode.NONE) {
            int mw = Math.min(360, this.width - 40);
            int mh = 150;
            int mx = (this.width - mw) / 2;
            int my = (this.height - mh) / 2;
            graphics.fill(mx, my, mx + mw, my + mh, 0xEE0F172A);
            graphics.renderOutline(mx, my, mw, mh, 0xFFFACC15);
        } else {
            graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xDD111827);
            graphics.renderOutline(panelX, panelY, panelW, panelH, 0xFF38BDF8);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // super.render invokes renderBackground() once and renders all widgets cleanly on top of the panel backdrop
        super.render(graphics, mouseX, mouseY, partialTick);

        if (modalMode != ModalMode.NONE) {
            renderModalOverlay(graphics);
            return;
        }

        graphics.drawCenteredString(this.font, this.title, panelX + panelW / 2, panelY + 8, 0xFFFACC15);

        if (activeTab == 0) {
            renderSaveTabContent(graphics);
        } else {
            renderCredentialsTabContent(graphics);
        }
    }

    private void renderSaveTabContent(GuiGraphics graphics) {
        int x = panelX + 14;
        int y = panelY + 54;

        if (!KybClientState.serverAllowSaving()) {
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.saving_disabled"), x, y, 0xFFFF5252);
            y += 14;
        }

        BlockPos p1 = KybClientState.pos1();
        BlockPos p2 = KybClientState.pos2();
        graphics.drawString(this.font,
                Component.translatable("gui.keepyourbuilding.pos1",
                        p1 == null ? Component.translatable("gui.keepyourbuilding.not_set") : KybClientState.formatPos(p1)),
                x, y, 0xFF67E8F9);
        graphics.drawString(this.font,
                Component.translatable("gui.keepyourbuilding.pos2",
                        p2 == null ? Component.translatable("gui.keepyourbuilding.not_set") : KybClientState.formatPos(p2)),
                x + (panelW - 28) / 2, y, 0xFFFDBA74);
        y += 16;

        if (!KybClientState.hasCompleteSelection()) {
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.selection_none"), x, y, panelW - 28, 0xFFCBD5E1);
            return;
        }

        int sx = KybClientState.selectionSizeX();
        int sy = KybClientState.selectionSizeY();
        int sz = KybClientState.selectionSizeZ();
        boolean within = KybClientState.isSelectionWithinLimits();
        graphics.drawString(this.font,
                Component.translatable("gui.keepyourbuilding.selection_size",
                        sx, sy, sz,
                        KybClientState.serverMaxSizeX(), KybClientState.serverMaxSizeY(), KybClientState.serverMaxSizeZ()),
                x, y, within ? 0xFF86EFAC : 0xFFFF5252);
        y += 15;

        if (!within) {
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.selection_oversize"), x, y, 0xFFFF5252);
            return;
        }

        KybPayloads.LockedRegionView overlap = KybClientState.findOverlappingLockedRegion();
        if (overlap != null) {
            graphics.drawString(this.font,
                    Component.translatable(overlap.activeUndo()
                            ? "gui.keepyourbuilding.selection_overlap_undo"
                            : "gui.keepyourbuilding.selection_overlap", overlap.name()).withStyle(ChatFormatting.BOLD),
                    x, y, 0xFFFF3B30);
            y += 13;
            String bounds = "(" + overlap.minX() + "," + overlap.minY() + "," + overlap.minZ() + ") ~ ("
                    + overlap.maxX() + "," + overlap.maxY() + "," + overlap.maxZ() + ")";
            graphics.drawString(this.font,
                    Component.translatable("gui.keepyourbuilding.selection_overlap_detail", bounds),
                    x, y, 0xFFFCA5A5);
            return;
        }

        int nonVanilla = KybClientState.nonVanillaBlockCount();
        if (nonVanilla > 0) {
            // Exact required red warning line
            graphics.drawString(this.font,
                    Component.translatable("gui.keepyourbuilding.non_vanilla_warning").withStyle(ChatFormatting.BOLD),
                    x, y, 0xFFFF3B30);
            y += 13;
            String samples = String.join(", ", KybClientState.nonVanillaBlockSamples());
            graphics.drawString(this.font,
                    Component.translatable("gui.keepyourbuilding.non_vanilla_detail", nonVanilla, truncate(samples, 42)),
                    x, y, 0xFFFCA5A5);
        }
    }

    private void renderCredentialsTabContent(GuiGraphics graphics) {
        List<ClientCredentialStore.StoredCredential> creds = KybClientState.credentialStore().listAll();
        if (creds.isEmpty()) {
            graphics.drawWordWrap(this.font,
                    Component.translatable("gui.keepyourbuilding.no_credentials"),
                    panelX + 16, panelY + 90, panelW - 32, 0xFFCBD5E1);
            return;
        }
        ClientCredentialStore.StoredCredential sel = selectedSchematicId == null
                ? null
                : KybClientState.credentialStore().findBySchematicId(selectedSchematicId).orElse(null);
        if (sel == null) return;

        int listW = credentialsListWidth();
        int rx = panelX + 10 + listW + 8;
        int rw = panelW - 20 - listW - 8;
        boolean compact = panelH < 265;
        int btnTopY = panelY + (compact ? 116 : 124);
        int ry = panelY + 72;

        ClientCredential c = sel.credential();
        KybPayloads.SchematicStatusView st = KybClientState.statusFor(c.schematicId);

        String titleName = (st != null && st.name() != null && !st.name().isBlank()) ? st.name() : c.name;
        int sx = st != null && st.sizeX() > 0 ? st.sizeX() : c.sizeX;
        int sy = st != null && st.sizeY() > 0 ? st.sizeY() : c.sizeY;
        int sz = st != null && st.sizeZ() > 0 ? st.sizeZ() : c.sizeZ;

        graphics.drawString(this.font, truncate(titleName, 18) + " (" + sx + "x" + sy + "x" + sz + ")", rx, ry, 0xFFFFFFFF);
        ry += 11;
        String idFull = c.schematicId == null ? "" : c.schematicId;
        String idLine = "ID: " + idFull;
        if (this.font.width(idLine) <= rw || idFull.length() <= 16) {
            graphics.drawString(this.font, idLine, rx, ry, 0xFF94A3B8);
            ry += 11;
        } else {
            graphics.drawString(this.font, "ID: " + idFull.substring(0, 16), rx, ry, 0xFF94A3B8);
            ry += 9;
            graphics.drawString(this.font, "    " + idFull.substring(16), rx, ry, 0xFF94A3B8);
            ry += 10;
        }
        graphics.drawString(this.font, statusFullComponent(st), rx, ry, statusColor(st));
        ry += 11;

        if (ry + 9 <= btnTopY) {
            boolean hasNonVanilla = (st != null ? st.hasNonVanillaBlocks() : c.hasNonVanillaBlocks);
            if (hasNonVanilla) {
                graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.non_vanilla_warning"), rx, ry, 0xFFFF3B30);
            } else if (!KybClientState.serverAllowPlacing()) {
                graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.placing_disabled"), rx, ry, 0xFFF59E0B);
            } else if (KybClientState.activePreview() != null
                    && KybClientState.activePreview().schematicId.equals(c.schematicId)) {
                graphics.drawString(this.font,
                        "Origin: " + KybClientState.formatPos(KybClientState.activePreview().origin),
                        rx, ry, 0xFF67E8F9);
            }
        }
    }

    private void renderModalOverlay(GuiGraphics graphics) {
        int mw = Math.min(360, this.width - 40);
        int mh = 150;
        int mx = (this.width - mw) / 2;
        int my = (this.height - mh) / 2;

        if (modalMode == ModalMode.IMPORT_KEY) {
            graphics.drawCenteredString(this.font, Component.translatable("gui.keepyourbuilding.import.title"), mx + mw / 2, my + 12, 0xFFFACC15);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.import.hint"), mx + 14, my + 28, mw - 28, 0xFFCBD5E1);
            if (modalFeedback != null) {
                graphics.drawWordWrap(this.font, modalFeedback, mx + 14, my + 84, mw - 28, modalFeedbackError ? 0xFFFF5252 : 0xFF4ADE80);
            }
        } else if (modalMode == ModalMode.CONFIRM_PLACE && KybClientState.activePreview() != null) {
            KybClientState.ActivePreview p = KybClientState.activePreview();
            graphics.drawCenteredString(this.font, Component.translatable("gui.keepyourbuilding.confirm_place.title"), mx + mw / 2, my + 10, 0xFFFACC15);
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.confirm_place.line1",
                    p.name, p.outSizeX() + "x" + p.outSizeY() + "x" + p.outSizeZ()), mx + 14, my + 28, 0xFFFFFFFF);
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.confirm_place.line2",
                    KybClientState.formatPos(p.origin),
                    p.rotation.degrees(),
                    KybWorldRenderer.mirrorDisplayName(p.mirror),
                    Component.translatable(p.ignoreAir ? "gui.keepyourbuilding.btn.ignore_air_on" : "gui.keepyourbuilding.btn.ignore_air_off")),
                    mx + 14, my + 42, 0xFF67E8F9);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_place.line3"), mx + 14, my + 58, mw - 28, 0xFFCBD5E1);
            if (p.data.hasNonVanillaBlocks()) {
                graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.non_vanilla_warning"), mx + 14, my + 102, 0xFFFF3B30);
            }
        } else if (modalMode == ModalMode.CONFIRM_UNDO && selectedSchematicId != null) {
            String name = KybClientState.credentialStore().findBySchematicId(selectedSchematicId)
                    .map(s -> s.credential().name).orElse(selectedSchematicId);
            graphics.drawCenteredString(this.font, Component.translatable("gui.keepyourbuilding.confirm_undo.title"), mx + mw / 2, my + 10, 0xFFFACC15);
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.confirm_undo.line1", name), mx + 14, my + 28, 0xFFFFFFFF);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_undo.line2"), mx + 14, my + 44, mw - 28, 0xFFFDE68A);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_undo.line3"), mx + 14, my + 86, mw - 28, 0xFF86EFAC);
        } else if (modalMode == ModalMode.CONFIRM_REVOKE && selectedSchematicId != null) {
            String name = KybClientState.credentialStore().findBySchematicId(selectedSchematicId)
                    .map(s -> s.credential().name).orElse(selectedSchematicId);
            KybPayloads.SchematicStatusView st = KybClientState.statusFor(selectedSchematicId);
            boolean willUnpack = st != null && st.willUnpackOnRevoke();
            graphics.drawCenteredString(this.font, Component.translatable("gui.keepyourbuilding.confirm_revoke.title"), mx + mw / 2, my + 10, 0xFFFF5252);
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.confirm_revoke.line1", name), mx + 14, my + 28, 0xFFFFFFFF);
            graphics.drawWordWrap(this.font,
                    Component.translatable(willUnpack
                            ? "gui.keepyourbuilding.confirm_revoke.line2_unpack"
                            : "gui.keepyourbuilding.confirm_revoke.line2_no_unpack"),
                    mx + 14, my + 44, mw - 28, 0xFFFDE68A);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_revoke.line3"), mx + 14, my + 86, mw - 28, 0xFFFCA5A5);
        } else if (modalMode == ModalMode.CONFIRM_FINALIZE && selectedSchematicId != null) {
            String name = KybClientState.credentialStore().findBySchematicId(selectedSchematicId)
                    .map(s -> s.credential().name).orElse(selectedSchematicId);
            graphics.drawCenteredString(this.font, Component.translatable("gui.keepyourbuilding.confirm_finalize.title"), mx + mw / 2, my + 10, 0xFFFACC15);
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.confirm_finalize.line1", name), mx + 14, my + 28, 0xFFFFFFFF);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_finalize.line2"), mx + 14, my + 44, mw - 28, 0xFFFDE68A);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_finalize.line3"), mx + 14, my + 86, mw - 28, 0xFF86EFAC);
        } else if (modalMode == ModalMode.CONFIRM_DELETE_LOCAL && selectedSchematicId != null) {
            String name = KybClientState.credentialStore().findBySchematicId(selectedSchematicId)
                    .map(s -> s.credential().name).orElse(selectedSchematicId);
            graphics.drawCenteredString(this.font, Component.translatable("gui.keepyourbuilding.confirm_delete_local.title"), mx + mw / 2, my + 10, 0xFFFF5252);
            graphics.drawString(this.font, Component.translatable("gui.keepyourbuilding.confirm_delete_local.line1", name), mx + 14, my + 28, 0xFFFFFFFF);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_delete_local.line2"), mx + 14, my + 44, mw - 28, 0xFFFDE68A);
            graphics.drawWordWrap(this.font, Component.translatable("gui.keepyourbuilding.confirm_delete_local.line3"), mx + 14, my + 86, mw - 28, 0xFFFCA5A5);
        }
    }

    private Component statusFullComponent(KybPayloads.SchematicStatusView st) {
        if (st == null) return Component.translatable("gui.keepyourbuilding.status.pending");
        if (st.undoable()) {
            return Component.translatable("gui.keepyourbuilding.status.undoable",
                    KybClientState.formatRemainingTime(st.undoDeadlineMillis()));
        }
        return switch (st.statusCode()) {
            case "UNUSED" -> Component.translatable("gui.keepyourbuilding.status.unused")
                    .append(st.hasActiveRevision() ? " (" + Component.translatable("gui.keepyourbuilding.status.revised").getString() + ")" : "");
            case "USED" -> Component.translatable("gui.keepyourbuilding.status.used");
            case "PLACING" -> Component.translatable("gui.keepyourbuilding.status.placing");
            case "UNDOING" -> Component.translatable("gui.keepyourbuilding.status.undoing");
            case "REVOKING" -> Component.translatable("gui.keepyourbuilding.status.revoking");
            case "REVOKED" -> Component.translatable("gui.keepyourbuilding.status.revoked");
            case "NOT_FOUND" -> Component.translatable("gui.keepyourbuilding.status.not_found");
            default -> Component.translatable("gui.keepyourbuilding.status.invalid");
        };
    }

    private String statusShortTag(KybPayloads.SchematicStatusView st) {
        if (st == null) return "...";
        if (st.undoable()) return "UNDO";
        return switch (st.statusCode()) {
            case "UNUSED" -> "OK";
            case "USED" -> "USED";
            case "REVOKED" -> "REV";
            case "NOT_FOUND" -> "404";
            default -> "ERR";
        };
    }

    private int statusColor(KybPayloads.SchematicStatusView st) {
        if (st == null) return 0xFF94A3B8;
        if (st.undoable()) return 0xFFFBBF24;
        return switch (st.statusCode()) {
            case "UNUSED" -> 0xFF4ADE80;
            case "USED" -> 0xFFF59E0B;
            default -> 0xFFFF5252;
        };
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, Math.max(1, max - 2)) + "..";
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
