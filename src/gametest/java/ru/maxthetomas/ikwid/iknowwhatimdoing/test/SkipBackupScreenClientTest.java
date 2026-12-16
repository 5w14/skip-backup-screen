package ru.maxthetomas.ikwid.iknowwhatimdoing.test;

import com.mojang.serialization.Lifecycle;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.gui.screens.BackupConfirmScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.core.registries.Registries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;

/**
 * Checks the load-time experimental backup prompt and preserves warnings outside the mod scope.
 */
public class SkipBackupScreenClientTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("skipbackup-gametest");

    @Override
    public void runTest(ClientGameTestContext context) {
        checkWarningsPreserved(context);
        checkLoadWarningSkipped(context);
    }

    private static void checkWarningsPreserved(ClientGameTestContext context) {
        for (Lifecycle lifecycle : new Lifecycle[]{Lifecycle.experimental(), Lifecycle.deprecated(1)}) {
            AtomicBoolean ran = new AtomicBoolean();
            boolean confirmShown = context.computeOnClient(client -> {
                WorldOpenFlows.confirmWorldCreation(client, null, lifecycle, () -> ran.set(true), false);
                return client.gui.screen() instanceof ConfirmScreen;
            });
            check(!ran.get(), "world creation waits for confirmation for " + lifecycle);
            check(confirmShown, "world creation warning is preserved for " + lifecycle);
        }
        context.takeScreenshot("creation-warning-preserved");
        context.runOnClient(client -> {
            try {
                var method = WorldOpenFlows.class.getDeclaredMethod("askForBackup",
                        net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess.class,
                        boolean.class, Runnable.class, Runnable.class);
                method.setAccessible(true);
                AtomicBoolean proceeded = new AtomicBoolean();
                method.invoke(client.createWorldOpenFlows(), null, true,
                        (Runnable) () -> proceeded.set(true), (Runnable) () -> {});
                check(!proceeded.get(), "old customized world does not proceed automatically");
                check(client.gui.screen() instanceof BackupConfirmScreen, "old customized world backup prompt is preserved");
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        });
        context.takeScreenshot("customized-warning-preserved");
        context.setScreen(TitleScreen::new);
    }

    private static void checkLoadWarningSkipped(ClientGameTestContext context) {
        TestWorldSave save;
        try (TestSingleplayerContext world = context.worldBuilder().create()) {
            world.getConnection().waitForChunksRender();
            save = world.getWorldSave();
        }

        // A data pack that adds a dimension makes the world generation settings experimental,
        // which makes vanilla show the backup and experimental settings screen on load.
        writeCustomDimensionPack(save.getSaveDirectory());

        // Open the world the way the world list does. TestWorldSave.open() is not used here because
        // it clicks through the backup screen by itself, which would hide the warning this mod removes.
        AtomicInteger warnings = new AtomicInteger();
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof BackupConfirmScreen || screen instanceof ConfirmScreen) {
                warnings.incrementAndGet();
            }
        });
        String levelId = save.getSaveDirectory().getFileName().toString();
        // The first load enables the new data pack. The second reopens the saved experimental world.
        for (int attempt = 1; attempt <= 2; attempt++) {
            context.runOnClient(client -> client.createWorldOpenFlows().openWorld(levelId, () -> {
                throw new AssertionError("World opening should not be canceled");
            }));
            context.waitFor(client -> client.gui.screen() instanceof BackupConfirmScreen || client.level != null, 1200);
            boolean backupScreenShown = context.computeOnClient(client -> client.gui.screen() instanceof BackupConfirmScreen);
            if (backupScreenShown) {
                context.takeScreenshot("skipbackup-unexpected-backup-screen");
            }
            check(!backupScreenShown, "no backup or experimental settings screen when loading the world");

            context.waitFor(client -> client.player != null && client.gui.screen() == null, 1200);
            String lifecycle = context.computeOnClient(client -> String.valueOf(client.getSingleplayerServer().getWorldData().worldGenSettingsLifecycle()));
            check(lifecycle.equals(Lifecycle.experimental().toString()), "the reopened world has experimental world generation settings (" + lifecycle + ")");
            ResourceKey<?> key = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("skipbackup_test", "test"));
            boolean dimensionLoaded = context.computeOnClient(client -> client.getSingleplayerServer().levelKeys().contains(key));
            check(dimensionLoaded, "the data pack dimension skipbackup_test:test is loaded");
            check(warnings.get() == 0, "no backup or confirmation screen appeared during normal world opening");
            context.waitTicks(20);
            context.takeScreenshot("skipbackup-world-loaded-" + attempt);

            // Leave the world the same way TestSingleplayerContext.close() does, and wait for the server thread to end.
            MinecraftServer server = context.computeOnClient(Minecraft::getSingleplayerServer);
            context.runOnClient(client -> {
                client.level.disconnect(Component.translatable("menu.savingLevel"));
                client.disconnect(new GenericMessageScreen(Component.translatable("menu.savingLevel")), false);
            });
            context.waitFor(client -> !server.getRunningThread().isAlive(), 1200);
            context.waitTicks(1);
            context.setScreen(TitleScreen::new);
        }
    }

    private static void writeCustomDimensionPack(Path saveDirectory) {
        Path pack = saveDirectory.resolve("datapacks").resolve("skipbackup_test");
        try {
            Files.createDirectories(pack.resolve("data/skipbackup_test/dimension"));
            Files.writeString(pack.resolve("pack.mcmeta"),
                    "{\"pack\":{\"description\":\"Skip Backup Screen gametest dimension\",\"min_format\":129,\"max_format\":129}}");
            Files.writeString(pack.resolve("data/skipbackup_test/dimension/test.json"),
                    "{\"type\":\"minecraft:overworld\",\"generator\":{\"type\":\"minecraft:debug\"}}");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        LOGGER.info("Wrote custom dimension data pack to {}", pack);
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError("Check failed: " + what);
        }
        LOGGER.info("ok: {}", what);
    }
}
