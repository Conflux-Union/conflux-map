package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.cache.MapCacheMigration;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfile;
import cn.net.rms.confluxmap.core.net.HelloPolicyS2C;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.WaypointService;
import cn.net.rms.confluxmap.mc.predict.ManualSeedService;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.world.ClientMultiworldService;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.KeyBinding;

/** Manual fallback and profile manager for client-only proxy world recognition. */
public final class ClientWorldSelectScreen extends ConfluxScreen {
    private static final int LIST_TOP = 54;
    private static final int ROW_HEIGHT = 24;
    private static final int GAP = 3;
    private static final int RENAME_WIDTH = 62;
    private static final int DELETE_WIDTH = 78;

    private final Screen parent;
    private final KeyBinding openMapKey;
    private final boolean openMapAfterSelection;
    private final ClientMultiworldService worlds;
    private final ManualSeedService manualSeedService;
    private final WaypointService waypoints;
    private final DeleteConfirmationGuard deleteConfirm = new DeleteConfirmationGuard();
    private final DeleteConfirmationGuard clearDimensionConfirm = new DeleteConfirmationGuard();
    private int scrollOffset;
    private int profileCount;
    private boolean waitingToOpenMap;
    private boolean assigningLegacyWaypoints;
    private String pendingDeleteId;
    private String selectedMigrationId;
    private boolean migrationConfirm;
    private CompletableFuture<MapCacheMigration.Result> migrationFuture;
    private CompletableFuture<ClientMultiworldService.ProfileMergeResult> localMergeFuture;
    private CompletableFuture<Boolean> clearDimensionFuture;
    private DimensionId clearingDimension;
    private String migrationMessage;
    private boolean migrationError;
    private boolean localMergeMode;
    private String localMergeSourceId;
    private String localMergeTargetId;
    private boolean clearDimensionMode;
    private String clearDimensionProfileId;
    private DimensionId pendingClearDimension;
    private List<DimensionId> clearDimensionOptions = List.of();

    public ClientWorldSelectScreen(
        final Screen parent,
        final KeyBinding openMapKey,
        final boolean openMapAfterSelection
    ) {
        super(Texts.translatable("confluxmap.screen.client_world.title"));
        final ConfluxMapClient app = ConfluxMapClient.get();
        this.parent = parent;
        this.openMapKey = openMapKey;
        this.openMapAfterSelection = openMapAfterSelection;
        this.worlds = app.clientMultiworldService();
        this.manualSeedService = app.manualSeedService();
        this.waypoints = app.waypointService();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        rebuild();
    }

    private void rebuild() {
        clearChildren();
        final List<ClientWorldProfile> profiles = worlds.profiles();
        final List<ClientMultiworldService.CompanionWorldView> companionWorlds =
            worlds.companionWorlds();
        final boolean authoritative = worlds.companionWorldIdentityAuthoritative();
        final int rowWidth = Math.min(440, Math.max(250, width - 24));
        final int rowX = width / 2 - rowWidth / 2;
        final int footerWidth = Math.min(440, rowWidth);
        final int footerX = width / 2 - footerWidth / 2;
        final boolean migrationBusy = migrationFuture != null
            || localMergeFuture != null
            || clearDimensionFuture != null;

        sanitizeTransientState(profiles);
        if (clearDimensionMode) {
            rebuildClearDimension(profiles, rowWidth, rowX, footerX, footerWidth, migrationBusy);
            return;
        }

        final int authorityRows = localMergeMode ? 0 : companionWorlds.size();
        profileCount = profiles.size() + authorityRows;
        final int visible = visibleRows();
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, profileCount - visible)));
        final int selectWidth = rowWidth - RENAME_WIDTH - DELETE_WIDTH - GAP * 2;
        final String currentId = authoritative
            ? null
            : worlds.currentProfile().map(ClientWorldProfile::id).orElse(null);
        final int end = Math.min(profileCount, scrollOffset + visible);
        for (int index = scrollOffset; index < end; index++) {
            final int y = LIST_TOP + (index - scrollOffset) * ROW_HEIGHT;
            if (index < authorityRows) {
                final ClientMultiworldService.CompanionWorldView world = companionWorlds.get(index);
                final ButtonWidget serverWorld = addDrawableChild(Widgets.button(
                    rowX, y, rowWidth - RENAME_WIDTH - GAP, 20,
                    Texts.literal((world.current() ? "✓ " : "") + companionWorldLabel(world)),
                    ignored -> { }
                ));
                serverWorld.active = false;
                final ButtonWidget renameServerWorld = addDrawableChild(Widgets.button(
                    rowX + rowWidth - RENAME_WIDTH, y, RENAME_WIDTH, 20,
                    Texts.translatable("confluxmap.screen.client_world.rename"),
                    ignored -> openCompanionWorldNameEditor(world)
                ));
                renameServerWorld.active = !migrationBusy;
                continue;
            }
            final ClientWorldProfile profile = profiles.get(index - authorityRows);
            if (assigningLegacyWaypoints) {
                final WorldIdentity target = worlds.worldIdentity(profile);
                final ButtonWidget assign = addDrawableChild(Widgets.button(
                    rowX, y, rowWidth, 20,
                    Texts.translatable(
                        "confluxmap.screen.client_world.migrate_target", profile.displayName()
                    ),
                    ignored -> assignLegacyWaypoints(profile)
                ));
                assign.active = !"world".equals(target.worldId());
                continue;
            }
            if (pendingDeleteId != null && pendingDeleteId.equals(profile.id())
                && deleteConfirm.isPending()) {
                addDeleteConfirmationRow(profile, rowX, y, rowWidth, migrationBusy);
                continue;
            }
            if (localMergeMode) {
                final String label;
                if (profile.id().equals(localMergeSourceId)) {
                    label = Texts.translatable(
                        "confluxmap.screen.client_world.local_merge_source", profile.displayName()
                    ).getString();
                } else if (profile.id().equals(localMergeTargetId)) {
                    label = Texts.translatable(
                        "confluxmap.screen.client_world.local_merge_target", profile.displayName()
                    ).getString();
                } else {
                    label = Texts.translatable(
                        "confluxmap.screen.client_world.local_merge_choose", profile.displayName()
                    ).getString();
                }
                final ButtonWidget choose = addDrawableChild(Widgets.button(
                    rowX, y, rowWidth, 20, Texts.literal(label),
                    ignored -> chooseLocalMergeProfile(profile.id())
                ));
                choose.active = !migrationBusy;
                continue;
            }
            final String prefix = profile.id().equals(currentId) ? "✓ " : "";
            final ButtonWidget select = addDrawableChild(Widgets.button(
                rowX, y, selectWidth, 20,
                Texts.literal(
                    (profile.id().equals(selectedMigrationId) ? "-> " : "")
                        + prefix + profile.displayName()
                ),
                ignored -> {
                    if (authoritative) {
                        selectMigrationSource(profile.id());
                    } else {
                        select(profile.id());
                    }
                }
            ));
            // The companion UUID controls active map storage. Keep old profiles visible for
            // review and waypoint migration, but do not silently fork the active map session.
            select.active = !migrationBusy;
            final ButtonWidget rename = addDrawableChild(Widgets.button(
                rowX + selectWidth + GAP, y, RENAME_WIDTH, 20,
                Texts.translatable("confluxmap.screen.client_world.rename"),
                ignored -> openNameEditor(profile)
            ));
            rename.active = !migrationBusy;
            final ButtonWidget delete = addDrawableChild(Widgets.button(
                rowX + selectWidth + GAP + RENAME_WIDTH + GAP, y, DELETE_WIDTH, 20,
                Texts.translatable("confluxmap.screen.client_world.delete"),
                ignored -> armDelete(profile.id())
            ));
            delete.active = !migrationBusy;
        }

        if (assigningLegacyWaypoints) {
            addFooterButton(
                footerX + footerWidth / 2 - 70, 140,
                "confluxmap.screen.client_world.migrate_cancel",
                ignored -> exitLegacyWaypointAssignment()
            );
            return;
        }
        if (localMergeMode) {
            rebuildLocalMergeFooter(profiles, footerX, footerWidth, migrationBusy);
            return;
        }

        final boolean canMerge = authoritative && selectedMigrationId != null;
        final boolean canMigrate = !authoritative && canMigrateLegacyWaypoints(profiles);
        final boolean showLocalMerge = !authoritative && profiles.size() >= 2;
        final boolean showClearDimension = !profiles.isEmpty();

        final List<ButtonWidget> footerButtons = new ArrayList<>(8);
        final ButtonWidget create = Widgets.button(
            0, 0, 80, 20,
            Texts.translatable("confluxmap.screen.client_world.create"),
            ignored -> openNameEditor(null)
        );
        create.active = !authoritative && !migrationBusy;
        footerButtons.add(create);
        if (canMerge) {
            final ButtonWidget merge = Widgets.button(
                0, 0, 80, 20,
                Texts.translatable(
                    migrationConfirm
                        ? "confluxmap.screen.client_world.merge_confirm"
                        : "confluxmap.screen.client_world.merge"
                ),
                ignored -> requestMerge()
            );
            merge.active = !migrationBusy;
            footerButtons.add(merge);
        } else if (canMigrate) {
            final ButtonWidget migrate = Widgets.button(
                0, 0, 80, 20,
                Texts.translatable("confluxmap.screen.client_world.migrate"),
                ignored -> {
                    assigningLegacyWaypoints = true;
                    migrationMessage = null;
                    migrationError = false;
                    rebuild();
                }
            );
            migrate.active = !migrationBusy;
            footerButtons.add(migrate);
        }
        if (showLocalMerge) {
            final ButtonWidget localMerge = Widgets.button(
                0, 0, 80, 20,
                Texts.translatable("confluxmap.screen.client_world.local_merge"),
                ignored -> enterLocalMergeMode()
            );
            localMerge.active = !migrationBusy;
            footerButtons.add(localMerge);
        }
        if (showClearDimension) {
            final ButtonWidget clearDim = Widgets.button(
                0, 0, 80, 20,
                Texts.translatable("confluxmap.screen.client_world.clear_dimension"),
                ignored -> enterClearDimensionMode()
            );
            clearDim.active = !migrationBusy;
            footerButtons.add(clearDim);
        }
        final ButtonWidget ignore = Widgets.button(
            0, 0, 80, 20,
            Texts.translatable("confluxmap.screen.client_world.ignore_once"),
            ignored -> ignoreCurrentSession()
        );
        ignore.active = !authoritative && !migrationBusy;
        footerButtons.add(ignore);
        final ButtonWidget aliases = Widgets.button(
            0, 0, 80, 20,
            Texts.translatable("confluxmap.screen.client_world.aliases"),
            ignored -> MinecraftAccess.setScreen(
                MinecraftClient.getInstance(), new ServerAliasScreen(this)
            )
        );
        aliases.active = !migrationBusy && worlds.currentServerId().isPresent();
        footerButtons.add(aliases);
        final ButtonWidget seedPreview = Widgets.button(
            0, 0, 80, 20,
            Texts.translatable("confluxmap.screen.client_world.seed_preview"),
            ignored -> MinecraftAccess.setScreen(
                MinecraftClient.getInstance(), new ManualSeedScreen(this)
            )
        );
        // This is also the recovery path when the server has just gained the companion plugin;
        // it must not depend on a pre-existing client profile selection.
        seedPreview.active = manualSeedService.available();
        footerButtons.add(seedPreview);
        footerButtons.add(Widgets.button(
            0, 0, 80, 20,
            Texts.translatable("confluxmap.screen.client_world.back"),
            ignored -> onClose()
        ));

        layoutFooterButtons(footerButtons, footerX, footerWidth);
    }

    private void layoutFooterButtons(
        final List<ButtonWidget> buttons,
        final int footerX,
        final int footerWidth
    ) {
        if (buttons.size() <= 4) {
            placeFooterRow(buttons, footerX, footerWidth, height - 28);
            return;
        }
        final int split = (buttons.size() + 1) / 2;
        placeFooterRow(buttons.subList(0, split), footerX, footerWidth, height - 52);
        placeFooterRow(buttons.subList(split, buttons.size()), footerX, footerWidth, height - 28);
    }

    private void placeFooterRow(
        final List<ButtonWidget> row,
        final int footerX,
        final int footerWidth,
        final int y
    ) {
        final int count = row.size();
        if (count == 0) {
            return;
        }
        final int buttonWidth = (footerWidth - GAP * (count - 1)) / count;
        for (int i = 0; i < count; i++) {
            final int x = footerX + i * (buttonWidth + GAP);
            final int w = i == count - 1
                ? footerWidth - buttonWidth * i - GAP * i
                : buttonWidth;
            final ButtonWidget button = row.get(i);
            Widgets.setX(button, x);
            Widgets.setY(button, y);
            button.setWidth(w);
            addDrawableChild(button);
        }
    }

    private void sanitizeTransientState(final List<ClientWorldProfile> profiles) {
        if (pendingDeleteId != null && profiles.stream().noneMatch(p -> p.id().equals(pendingDeleteId))) {
            pendingDeleteId = null;
            deleteConfirm.reset();
        }
        if (localMergeMode && profiles.size() < 2) {
            localMergeMode = false;
            resetLocalMergeSelection();
        }
        if (localMergeMode && !profiles.stream().anyMatch(p -> p.id().equals(localMergeSourceId))) {
            localMergeSourceId = null;
        }
        if (localMergeMode && !profiles.stream().anyMatch(p -> p.id().equals(localMergeTargetId))) {
            localMergeTargetId = null;
        }
        if (clearDimensionMode && clearDimensionProfileId != null
            && profiles.stream().noneMatch(p -> p.id().equals(clearDimensionProfileId))) {
            clearDimensionMode = false;
            clearDimensionProfileId = null;
            pendingClearDimension = null;
            clearDimensionConfirm.reset();
        }
        if (localMergeSourceId != null && localMergeTargetId != null
            && localMergeSourceId.equals(localMergeTargetId)) {
            localMergeTargetId = null;
        }
    }

    private void addDeleteConfirmationRow(
        final ClientWorldProfile profile,
        final int rowX,
        final int y,
        final int rowWidth,
        final boolean migrationBusy
    ) {
        final int buttonWidth = (rowWidth - GAP * 2) / 3;
        final ButtonWidget recordOnly = addDrawableChild(Widgets.button(
            rowX, y, buttonWidth, 20,
            Texts.translatable("confluxmap.screen.client_world.delete_record_only"),
            ignored -> confirmDeleteChoice(profile.id(), false)
        ));
        recordOnly.active = !migrationBusy;
        final ButtonWidget withData = addDrawableChild(Widgets.button(
            rowX + buttonWidth + GAP, y, buttonWidth, 20,
            Texts.translatable("confluxmap.screen.client_world.delete_with_data"),
            ignored -> confirmDeleteChoice(profile.id(), true)
        ));
        withData.active = !migrationBusy;
        addDrawableChild(Widgets.button(
            rowX + (buttonWidth + GAP) * 2, y,
            rowWidth - (buttonWidth + GAP) * 2, 20,
            Texts.translatable("confluxmap.screen.client_world.migrate_cancel"),
            ignored -> cancelDelete()
        ));
    }

    private void rebuildLocalMergeFooter(
        final List<ClientWorldProfile> profiles,
        final int footerX,
        final int footerWidth,
        final boolean migrationBusy
    ) {
        final int buttonWidth = (footerWidth - GAP) / 2;
        final boolean ready = localMergeSourceId != null && localMergeTargetId != null;
        final ButtonWidget confirm = addDrawableChild(Widgets.button(
            footerX, height - 28, buttonWidth, 20,
            Texts.translatable(
                migrationConfirm
                    ? "confluxmap.screen.client_world.local_merge_confirm"
                    : "confluxmap.screen.client_world.local_merge"
            ),
            ignored -> requestLocalMerge()
        ));
        confirm.active = ready && !migrationBusy;
        addDrawableChild(Widgets.button(
            footerX + buttonWidth + GAP, height - 28, footerWidth - buttonWidth - GAP, 20,
            Texts.translatable("confluxmap.screen.client_world.migrate_cancel"),
            ignored -> {
                localMergeMode = false;
                resetLocalMergeSelection();
                migrationConfirm = false;
                migrationMessage = null;
                migrationError = false;
                rebuild();
            }
        ));
    }

    private void rebuildClearDimension(
        final List<ClientWorldProfile> profiles,
        final int rowWidth,
        final int rowX,
        final int footerX,
        final int footerWidth,
        final boolean migrationBusy
    ) {
        final int visible = visibleRows();
        if (clearDimensionProfileId == null) {
            clearDimensionOptions = List.of();
            profileCount = profiles.size();
            scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, profileCount - visible)));
            final int end = Math.min(profileCount, scrollOffset + visible);
            for (int index = scrollOffset; index < end; index++) {
                final ClientWorldProfile profile = profiles.get(index);
                final int y = LIST_TOP + (index - scrollOffset) * ROW_HEIGHT;
                final ButtonWidget choose = addDrawableChild(Widgets.button(
                    rowX, y, rowWidth, 20,
                    Texts.translatable(
                        "confluxmap.screen.client_world.clear_dimension_choose_profile",
                        profile.displayName()
                    ),
                    ignored -> {
                        clearDimensionProfileId = profile.id();
                        pendingClearDimension = null;
                        clearDimensionConfirm.reset();
                        migrationMessage = null;
                        migrationError = false;
                        rebuild();
                    }
                ));
                choose.active = !migrationBusy;
            }
            addFooterButton(
                footerX + footerWidth / 2 - 70, 140,
                "confluxmap.screen.client_world.migrate_cancel",
                ignored -> exitClearDimensionMode()
            );
            return;
        }
        clearDimensionOptions = worlds.cachedDimensions(clearDimensionProfileId, candidateDimensions());
        profileCount = clearDimensionOptions.size();
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, profileCount - visible)));
        final int end = Math.min(profileCount, scrollOffset + visible);
        for (int index = scrollOffset; index < end; index++) {
            final DimensionId dimension = clearDimensionOptions.get(index);
            final boolean pending = dimension.equals(pendingClearDimension)
                && clearDimensionConfirm.isPending();
            final int y = LIST_TOP + (index - scrollOffset) * ROW_HEIGHT;
            final ButtonWidget clear = addDrawableChild(Widgets.button(
                rowX, y, rowWidth, 20,
                Texts.translatable(
                    pending
                        ? "confluxmap.screen.client_world.clear_dimension_confirm"
                        : "confluxmap.screen.client_world.clear_dimension_row",
                    dimension.toString()
                ),
                ignored -> requestClearDimension(clearDimensionProfileId, dimension)
            ));
            clear.active = !migrationBusy;
        }
        addFooterButton(
            footerX + footerWidth / 2 - 70, 140,
            "confluxmap.screen.client_world.migrate_cancel",
            ignored -> exitClearDimensionMode()
        );
    }

    private void addFooterButton(
        final int x,
        final int buttonWidth,
        final String key,
        final ButtonWidget.PressAction action
    ) {
        addDrawableChild(Widgets.button(x, height - 28, buttonWidth, 20, Texts.translatable(key), action));
    }

    private boolean canMigrateLegacyWaypoints(final List<ClientWorldProfile> profiles) {
        for (final ClientWorldProfile profile : profiles) {
            final WorldIdentity target = worlds.worldIdentity(profile);
            if (!"world".equals(target.worldId())
                && waypoints.hasLegacyMultiplayerWaypoints(target.serverId())) {
                return true;
            }
        }
        return false;
    }

    private void assignLegacyWaypoints(final ClientWorldProfile profile) {
        final WaypointService.LegacyMigrationResult result =
            waypoints.migrateLegacyMultiplayerWaypoints(worlds.worldIdentity(profile));
        if (result.status() == WaypointService.LegacyMigrationStatus.APPLIED) {
            assigningLegacyWaypoints = false;
            migrationError = false;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.migrate_success",
                result.migratedWaypoints(),
                profile.displayName(),
                result.skippedDuplicates()
            ).getString();
        } else {
            migrationError = true;
            migrationMessage = Texts.translatable(migrationFailureKey(result.status())).getString();
        }
        rebuild();
    }

    private void exitLegacyWaypointAssignment() {
        assigningLegacyWaypoints = false;
        migrationMessage = null;
        migrationError = false;
        rebuild();
    }

    private static String migrationFailureKey(
        final WaypointService.LegacyMigrationStatus status
    ) {
        return switch (status) {
            case SOURCE_NOT_FOUND -> "confluxmap.screen.client_world.migrate_source_missing";
            case SOURCE_IS_TARGET -> "confluxmap.screen.client_world.migrate_same_world";
            case SOURCE_READ_ONLY -> "confluxmap.screen.client_world.migrate_source_read_only";
            case TARGET_READ_ONLY -> "confluxmap.screen.client_world.migrate_target_read_only";
            case FAILED -> "confluxmap.screen.client_world.migrate_failed";
            case APPLIED -> throw new IllegalArgumentException("applied migration is not a failure");
        };
    }

    @Override
    public void tick() {
        if (migrationFuture != null && migrationFuture.isDone()) {
            final CompletableFuture<MapCacheMigration.Result> completed = migrationFuture;
            migrationFuture = null;
            migrationConfirm = false;
            try {
                final MapCacheMigration.Result result = completed.join();
                if (result.status() == MapCacheMigration.Status.APPLIED) {
                    migrationError = false;
                    migrationMessage = Texts.translatable(
                        "confluxmap.screen.client_world.merge_success",
                        result.migratedChunks(), result.copiedRegions(), result.mergedRegions()
                    ).getString();
                    selectedMigrationId = null;
                } else {
                    migrationError = true;
                    migrationMessage = Texts.translatable(
                        cacheMigrationFailureKey(result.status())
                    ).getString();
                }
            } catch (final CompletionException | IllegalStateException error) {
                migrationError = true;
                migrationMessage = Texts.translatable(
                    "confluxmap.screen.client_world.merge_failed"
                ).getString();
            }
            rebuild();
        }
        if (clearDimensionFuture != null && clearDimensionFuture.isDone()) {
            final CompletableFuture<Boolean> completed = clearDimensionFuture;
            final DimensionId targetDim = clearingDimension;
            clearDimensionFuture = null;
            clearingDimension = null;
            boolean cleared = false;
            try {
                cleared = Boolean.TRUE.equals(completed.join());
            } catch (final CompletionException | IllegalStateException ignored) {
                cleared = false;
            }
            migrationError = !cleared;
            migrationMessage = Texts.translatable(
                cleared
                    ? "confluxmap.screen.client_world.clear_dimension_done"
                    : "confluxmap.screen.client_world.clear_dimension_failed",
                targetDim == null ? "" : targetDim.toString()
            ).getString();
            rebuild();
        }
        if (localMergeFuture != null && localMergeFuture.isDone()) {
            final CompletableFuture<ClientMultiworldService.ProfileMergeResult> completed =
                localMergeFuture;
            localMergeFuture = null;
            migrationConfirm = false;
            try {
                final ClientMultiworldService.ProfileMergeResult result = completed.join();
                if (result.applied()) {
                    migrationError = false;
                    migrationMessage = Texts.translatable(
                        "confluxmap.screen.client_world.local_merge_success",
                        result.migratedChunks(),
                        result.copiedRegions(),
                        result.mergedRegions(),
                        result.migratedWaypoints(),
                        result.migratedAnnotations()
                    ).getString();
                    localMergeMode = false;
                    resetLocalMergeSelection();
                } else {
                    migrationError = true;
                    migrationMessage = Texts.translatable(
                        localMergeFailureKey(result.status())
                    ).getString();
                }
            } catch (final CompletionException | IllegalStateException error) {
                migrationError = true;
                migrationMessage = Texts.translatable(
                    "confluxmap.screen.client_world.local_merge_failed"
                ).getString();
            }
            rebuild();
        }
        if (clearDimensionFuture != null && clearDimensionFuture.isDone()) {
            final CompletableFuture<Boolean> completed = clearDimensionFuture;
            final DimensionId targetDim = clearingDimension;
            clearDimensionFuture = null;
            clearingDimension = null;
            boolean cleared = false;
            try {
                cleared = Boolean.TRUE.equals(completed.join());
            } catch (final CompletionException | IllegalStateException ignored) {
                cleared = false;
            }
            migrationError = !cleared;
            migrationMessage = Texts.translatable(
                cleared
                    ? "confluxmap.screen.client_world.clear_dimension_done"
                    : "confluxmap.screen.client_world.clear_dimension_failed",
                targetDim == null ? "" : targetDim.toString()
            ).getString();
            rebuild();
        }
        if (waitingToOpenMap && ConfluxMapClient.get().sessionGuard().current().active()) {
            waitingToOpenMap = false;
            MinecraftAccess.setScreen(MinecraftClient.getInstance(), new FullscreenMapScreen(openMapKey));
        }
    }

    private void ignoreCurrentSession() {
        clearPendingActions();
        migrationMessage = null;
        migrationError = false;
        worlds.ignoreCurrentSession();
        if (parent != null) {
            requestClose(parent);
        } else {
            requestClose(null);
        }
    }

    private void select(final String profileId) {
        clearPendingActions();
        migrationMessage = null;
        migrationError = false;
        worlds.select(profileId);
        finishSelection();
    }

    /** Selects an old client profile as a migration source without switching active map storage. */
    private void selectMigrationSource(final String profileId) {
        clearPendingActions();
        migrationConfirm = false;
        migrationMessage = null;
        migrationError = false;
        selectedMigrationId = profileId.equals(selectedMigrationId) ? null : profileId;
        if (selectedMigrationId != null) {
            final ClientWorldProfile profile = worlds.profiles().stream()
                .filter(candidate -> candidate.id().equals(selectedMigrationId))
                .findFirst()
                .orElse(null);
            if (profile != null) {
                migrationMessage = Texts.translatable(
                    "confluxmap.screen.client_world.merge_source_selected", profile.displayName()
                ).getString();
            }
        }
        rebuild();
    }

    private void requestMerge() {
        if (selectedMigrationId == null || migrationFuture != null) {
            return;
        }
        if (!migrationConfirm) {
            migrationConfirm = true;
            migrationError = false;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.merge_warning"
            ).getString();
            rebuild();
            return;
        }

        final ClientMultiworldService.ProfileMigrationPreparation preparation =
            worlds.prepareProfileMigration(selectedMigrationId);
        if (!preparation.ready()) {
            migrationConfirm = false;
            migrationError = true;
            migrationMessage = Texts.translatable(
                profileMigrationFailureKey(preparation.status())
            ).getString();
            rebuild();
            return;
        }

        // End the active session first. RegionCacheService queues its final flush on the same IO
        // executor used by executeProfileMigration, so the merge cannot race dirty map writes.
        ConfluxMapClient.get().sessionTracker().endSession();
        migrationError = false;
        migrationMessage = Texts.translatable(
            "confluxmap.screen.client_world.merge_running"
        ).getString();
        try {
            migrationFuture = worlds.executeProfileMigration(preparation);
        } catch (final RuntimeException error) {
            migrationConfirm = false;
            migrationError = true;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.merge_failed"
            ).getString();
        }
        rebuild();
    }

    private void enterLocalMergeMode() {
        clearPendingActions();
        localMergeMode = true;
        resetLocalMergeSelection();
        migrationConfirm = false;
        migrationMessage = null;
        migrationError = false;
        rebuild();
    }

    private void chooseLocalMergeProfile(final String profileId) {
        if (profileId.equals(localMergeSourceId)) {
            localMergeSourceId = null;
            localMergeTargetId = null;
        } else if (profileId.equals(localMergeTargetId)) {
            localMergeTargetId = null;
        } else if (localMergeSourceId == null) {
            localMergeSourceId = profileId;
        } else {
            localMergeTargetId = profileId;
        }
        migrationConfirm = false;
        migrationMessage = null;
        migrationError = false;
        rebuild();
    }

    private void requestLocalMerge() {
        if (localMergeSourceId == null || localMergeTargetId == null || localMergeFuture != null) {
            return;
        }
        if (!migrationConfirm) {
            migrationConfirm = true;
            migrationError = false;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.local_merge_warning"
            ).getString();
            rebuild();
            return;
        }
        migrationConfirm = false;
        migrationError = false;
        migrationMessage = Texts.translatable(
            "confluxmap.screen.client_world.local_merge_running"
        ).getString();
        try {
            localMergeFuture = worlds.mergeProfiles(localMergeSourceId, localMergeTargetId);
        } catch (final RuntimeException error) {
            migrationError = true;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.local_merge_failed"
            ).getString();
        }
        rebuild();
    }

    private void resetLocalMergeSelection() {
        localMergeSourceId = null;
        localMergeTargetId = null;
    }

    private void enterClearDimensionMode() {
        clearPendingActions();
        clearDimensionMode = true;
        clearDimensionProfileId = null;
        pendingClearDimension = null;
        clearDimensionConfirm.reset();
        clearDimensionOptions = List.of();
        migrationMessage = null;
        migrationError = false;
        rebuild();
    }

    private void exitClearDimensionMode() {
        clearDimensionMode = false;
        clearDimensionProfileId = null;
        pendingClearDimension = null;
        clearDimensionConfirm.reset();
        clearDimensionOptions = List.of();
        migrationConfirm = false;
        rebuild();
    }

    private void requestClearDimension(final String profileId, final DimensionId dimension) {
        if (clearDimensionFuture != null) {
            return;
        }
        if (pendingClearDimension != null && pendingClearDimension.equals(dimension)) {
            if (!clearDimensionConfirm.tryConfirm(null)) {
                rebuild();
                return;
            }
            clearDimensionConfirm.reset();
            pendingClearDimension = null;
            clearingDimension = dimension;
            clearDimensionFuture = worlds.clearDimensionAsync(profileId, dimension);
            migrationError = false;
            migrationMessage = null;
        } else {
            clearDimensionConfirm.reset();
            clearDimensionConfirm.tryConfirm(null);
            pendingClearDimension = dimension;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.clear_dimension_confirm", dimension.toString()
            ).getString();
            migrationError = false;
        }
        rebuild();
    }

    private List<DimensionId> candidateDimensions() {
        final LinkedHashSet<DimensionId> dimensions = new LinkedHashSet<>();
        dimensions.add(DimensionId.OVERWORLD);
        dimensions.add(DimensionId.NETHER);
        dimensions.add(DimensionId.END);
        final ConfluxMapClient app = ConfluxMapClient.get();
        if (app != null) {
            final SessionGuard.Session session = app.sessionGuard().current();
            if (session.active()) {
                dimensions.add(session.dimension());
            }
            final HelloPolicyS2C policy = app.companionSession().policy();
            if (policy != null) {
                for (final HelloPolicyS2C.DimDescriptor descriptor : policy.dims()) {
                    dimensions.add(DimensionId.parse(descriptor.dimId()));
                }
            }
        }
        return List.copyOf(dimensions);
    }

    private void armDelete(final String profileId) {
        clearPendingActions();
        deleteConfirm.reset();
        deleteConfirm.tryConfirm(null);
        pendingDeleteId = profileId;
        migrationMessage = null;
        migrationError = false;
        rebuild();
    }

    private void cancelDelete() {
        pendingDeleteId = null;
        deleteConfirm.reset();
        rebuild();
    }

    private void confirmDeleteChoice(final String profileId, final boolean deleteData) {
        if (!deleteConfirm.tryConfirm(null)) {
            rebuild();
            return;
        }
        deleteConfirm.reset();
        pendingDeleteId = null;
        migrationMessage = null;
        migrationError = false;
        final boolean removed = worlds.deleteProfile(profileId, deleteData);
        if (removed) {
            if (profileId.equals(selectedMigrationId)) {
                selectedMigrationId = null;
            }
            if (profileId.equals(localMergeSourceId)) {
                localMergeSourceId = null;
            }
            if (profileId.equals(localMergeTargetId)) {
                localMergeTargetId = null;
            }
            migrationMessage = Texts.translatable(
                deleteData
                    ? "confluxmap.screen.client_world.delete_done_data"
                    : "confluxmap.screen.client_world.delete_done_record"
            ).getString();
        } else {
            migrationError = true;
            migrationMessage = Texts.translatable(
                "confluxmap.screen.client_world.delete_failed"
            ).getString();
        }
        rebuild();
    }

    private void clearPendingActions() {
        pendingDeleteId = null;
        deleteConfirm.reset();
        clearConfirmReset();
    }

    private void clearConfirmReset() {
        pendingClearDimension = null;
        clearDimensionConfirm.reset();
    }

    private static String profileMigrationFailureKey(
        final ClientMultiworldService.ProfileMigrationStatus status
    ) {
        return switch (status) {
            case NOT_CONNECTED -> "confluxmap.screen.client_world.merge_not_connected";
            case COMPANION_REQUIRED -> "confluxmap.screen.client_world.merge_server_required";
            case SEED_UNKNOWN -> "confluxmap.screen.client_world.merge_seed_unknown";
            case SEED_MISMATCH -> "confluxmap.screen.client_world.merge_seed_mismatch";
            case SOURCE_IS_TARGET -> "confluxmap.screen.client_world.merge_same_target";
            case ALREADY_RUNNING -> "confluxmap.screen.client_world.merge_running";
            case READY -> throw new IllegalArgumentException("ready migration is not a failure");
        };
    }

    private static String localMergeFailureKey(
        final ClientMultiworldService.ProfileMergeStatus status
    ) {
        return switch (status) {
            case NOT_CONNECTED -> "confluxmap.screen.client_world.merge_not_connected";
            case SOURCE_NOT_FOUND -> "confluxmap.screen.client_world.local_merge_source_missing";
            case TARGET_NOT_FOUND -> "confluxmap.screen.client_world.local_merge_target_missing";
            case SOURCE_IS_TARGET -> "confluxmap.screen.client_world.merge_same_target";
            case ALREADY_RUNNING -> "confluxmap.screen.client_world.merge_running";
            case FAILED -> "confluxmap.screen.client_world.local_merge_failed";
            case APPLIED -> throw new IllegalArgumentException("applied merge is not a failure");
        };
    }

    private static String cacheMigrationFailureKey(final MapCacheMigration.Status status) {
        return switch (status) {
            case SOURCE_NOT_FOUND -> "confluxmap.screen.client_world.merge_source_missing";
            case SOURCE_IS_TARGET -> "confluxmap.screen.client_world.merge_same_target";
            case FAILED -> "confluxmap.screen.client_world.merge_failed";
            case APPLIED -> throw new IllegalArgumentException("applied migration is not a failure");
        };
    }

    /**
     * The server owns this world's identity, so the only name it can carry is one the player
     * chose. Unnamed worlds are numbered per server rather than shown as their raw UUID.
     */
    private String companionWorldLabel(final ClientMultiworldService.CompanionWorldView world) {
        return world.name().orElseGet(() -> Texts.translatable(
            "confluxmap.screen.client_world.server_world_unnamed", world.ordinal()
        ).getString());
    }

    private void openCompanionWorldNameEditor(
        final ClientMultiworldService.CompanionWorldView world
    ) {
        clearPendingActions();
        migrationMessage = null;
        migrationError = false;
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), new ClientWorldNameScreen(
            this,
            world.name().orElse(null),
            name -> {
                worlds.renameCompanionWorld(world.worldId(), name);
                rebuild();
            },
            Texts.translatable("confluxmap.screen.client_world.server_world_rename_title"),
            "confluxmap.screen.client_world.server_world_name"
        ));
    }

    private void openNameEditor(final ClientWorldProfile profile) {
        clearPendingActions();
        migrationMessage = null;
        migrationError = false;
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), new ClientWorldNameScreen(
            this,
            profile == null ? null : profile.displayName(),
            name -> {
                if (profile == null) {
                    worlds.createAndSelect(name);
                    finishSelection();
                } else {
                    worlds.rename(profile.id(), name);
                    rebuild();
                }
            }
        ));
    }

    private void finishSelection() {
        if (parent != null) {
            requestClose(parent);
        } else if (openMapAfterSelection) {
            waitingToOpenMap = true;
            rebuild();
        }
        if (clearDimensionFuture != null && clearDimensionFuture.isDone()) {
            final CompletableFuture<Boolean> completed = clearDimensionFuture;
            final DimensionId targetDim = clearingDimension;
            clearDimensionFuture = null;
            clearingDimension = null;
            boolean cleared = false;
            try {
                cleared = Boolean.TRUE.equals(completed.join());
            } catch (final CompletionException | IllegalStateException ignored) {
                cleared = false;
            }
            migrationError = !cleared;
            migrationMessage = Texts.translatable(
                cleared
                    ? "confluxmap.screen.client_world.clear_dimension_done"
                    : "confluxmap.screen.client_world.clear_dimension_failed",
                targetDim == null ? "" : targetDim.toString()
            ).getString();
            rebuild();
        } else {
            requestClose(null);
        }
    }

    private int visibleRows() {
        final int footerReserve = !assigningLegacyWaypoints && !localMergeMode && !clearDimensionMode
            ? 62
            : 38;
        return Math.max(1, (height - LIST_TOP - footerReserve) / ROW_HEIGHT);
    }

    @Override
    //#if MC>=12002
    //$$ public boolean mouseScrolled(
    //$$     final double mouseX,
    //$$     final double mouseY,
    //$$     final double horizontalAmount,
    //$$     final double amount
    //$$ ) {
    //#else
    public boolean mouseScrolled(final double mouseX, final double mouseY, final double amount) {
    //#endif
        if (isClosing()) {
            return true;
        }
        final int rowWidth = Math.min(440, Math.max(250, width - 24));
        final boolean overList = mouseX >= width / 2 - rowWidth / 2
            && mouseX <= width / 2 + rowWidth / 2 + 6
            && mouseY >= LIST_TOP && mouseY <= LIST_TOP + visibleRows() * ROW_HEIGHT;
        if (amount != 0 && overList && profileCount > visibleRows()) {
            scrollOffset -= (int) Math.signum(amount);
            rebuild();
            return true;
        }
        //#if MC>=12002
        //$$ return super.mouseScrolled(mouseX, mouseY, horizontalAmount, amount);
        //#else
        return super.mouseScrolled(mouseX, mouseY, amount);
        //#endif
    }

    @Override
    public void onClose() {
        requestClose(parent);
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float tickDelta) {
        draw.renderBackground(this, mouseX, mouseY, tickDelta);
        drawCentered(draw, getTitle().getString(), 14, 0xFFFFFFFF);
        final String prompt;
        final int promptColor;
        if (migrationMessage != null) {
            prompt = migrationMessage;
            promptColor = migrationError ? 0xFFFF7777 : 0xFF77FF77;
        } else if (assigningLegacyWaypoints) {
            prompt = Texts.translatable("confluxmap.screen.client_world.migrate_prompt").getString();
            promptColor = 0xFFFFCC55;
        } else if (localMergeMode) {
            prompt = Texts.translatable("confluxmap.screen.client_world.local_merge_prompt").getString();
            promptColor = 0xFFFFCC55;
        } else if (clearDimensionMode) {
            prompt = Texts.translatable(
                clearDimensionProfileId == null
                    ? "confluxmap.screen.client_world.clear_dimension_prompt"
                    : "confluxmap.screen.client_world.clear_dimension_prompt_dimension"
            ).getString();
            promptColor = 0xFFFFCC55;
        } else {
            final String promptKey = worlds.companionWorldIdentityAuthoritative()
                ? "confluxmap.screen.client_world.companion"
                : worlds.needsSelection()
                ? "confluxmap.screen.client_world.ambiguous"
                : "confluxmap.screen.client_world.prompt";
            prompt = Texts.translatable(promptKey).getString();
            promptColor = worlds.needsSelection() ? 0xFFFFCC55 : 0xFFBBBBBB;
        }
        drawCentered(draw, prompt, 34, promptColor);
        if (profileCount == 0 && !assigningLegacyWaypoints && !localMergeMode) {
            final String emptyKey = clearDimensionMode
                ? "confluxmap.screen.client_world.clear_dimension_empty"
                : "confluxmap.screen.client_world.empty";
            drawCentered(draw, Texts.translatable(emptyKey).getString(), 70, 0xFFBBBBBB);
        }
        final int rowWidth = Math.min(440, Math.max(250, width - 24));
        drawListScrollbar(
            draw,
            width / 2 + rowWidth / 2 + 3,
            LIST_TOP,
            visibleRows() * ROW_HEIGHT - 4,
            profileCount,
            visibleRows(),
            scrollOffset
        );
    }

    private void drawCentered(final GuiDraw draw, final String text, final float y, final int color) {
        draw.drawTextWithShadow(
            this.textRenderer, text, width / 2f - this.textRenderer.getWidth(text) / 2f, y, color
        );
    }
}
