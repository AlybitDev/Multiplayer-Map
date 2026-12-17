package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OverviewServiceTest {
    @TempDir
    Path tempDir;

    private static byte[] solidPixels(int argb) {
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        for (int i = 0; i < Protocol.PIXELS_PER_CHUNK; i++) {
            pixels[i * 4] = (byte) (argb >>> 16);
            pixels[i * 4 + 1] = (byte) (argb >>> 8);
            pixels[i * 4 + 2] = (byte) argb;
            pixels[i * 4 + 3] = (byte) (argb >>> 24);
        }
        return pixels;
    }

    @Test
    void concurrentUploadExtendingBoundsDoesNotCrashOverviewBuild() throws Exception {
        RegionStore store = new RegionStore(tempDir.resolve("bounds-race"), 8);
        store.applyUpdates("w", "d:dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xffff0000))), 1L);
        AtomicBoolean injectOnce = new AtomicBoolean(true);
        OverviewService service = new OverviewService(store, 4, () -> {
        }, () -> {
            if (injectOnce.compareAndSet(true, false)) {
                // Simulate an upload adding a chunk far outside the bounds read a moment ago.
                store.applyUpdates("w", "d:dim", List.of(
                        new RegionStore.ChunkUpdate(0, 16, solidPixels(0xff00ff00))), 2L);
            }
        });

        OverviewService.Overview overview = service.getOverview("w", "d:dim");
        assertNotNull(overview);
        assertEquals(0L, overview.minBlockZ());
        assertEquals(272L, overview.maxBlockZ());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(overview.png()));
        assertEquals(30, image.getWidth());
        assertEquals(512, image.getHeight());
        assertEquals(0xffff0000, image.getRGB(5, 5));
        assertEquals(0xff00ff00, image.getRGB(5, 500));
    }

    @Test
    void invalidationDuringBuildPreventsCachingTheOldOverview() throws Exception {
        RegionStore store = new RegionStore(tempDir, 8);
        store.applyUpdates("w", "d:dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xffff0000))), 1L);

        AtomicBoolean overlapOnce = new AtomicBoolean(true);
        OverviewService[] holder = new OverviewService[1];
        holder[0] = new OverviewService(store, 4, () -> {
            if (overlapOnce.compareAndSet(true, false)) {
                // Simulate an upload committing and invalidating while the old overview is built.
                store.applyUpdates("w", "d:dim",
                        List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xff0000ff))), 2L);
                holder[0].invalidate("w", "d:dim");
            }
        });

        OverviewService.Overview first = holder[0].getOverview("w", "d:dim");
        assertNotNull(first);
        BufferedImage firstImage = ImageIO.read(new ByteArrayInputStream(first.png()));
        assertEquals(0xffff0000, firstImage.getRGB(0, 0));

        OverviewService.Overview second = holder[0].getOverview("w", "d:dim");
        assertNotNull(second);
        BufferedImage secondImage = ImageIO.read(new ByteArrayInputStream(second.png()));
        assertEquals(0xff0000ff, secondImage.getRGB(0, 0), "a post-upload GET must not reuse the old overview");
        assertEquals(0, holder[0].activeRevisionCountForTest(), "revision entries must be released after builds");

        // Invalidation without an active build must not retain a revision entry either.
        holder[0].invalidate("w", "d:dim");
        assertEquals(0, holder[0].activeRevisionCountForTest());
    }

    @Test
    void uploadCannotCommitWhileOverviewSnapshotHoldsDimensionLock() throws Exception {
        RegionStore store = new RegionStore(tempDir.resolve("snapshot-lock"), 8);
        store.applyUpdates("w", "d:dim",
                List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xffff0000))), 1L);
        CountDownLatch snapshotEntered = new CountDownLatch(1);
        CountDownLatch releaseSnapshot = new CountDownLatch(1);
        CountDownLatch uploadCommitted = new CountDownLatch(1);
        OverviewService service = new OverviewService(store, 4, () -> {
        }, () -> {
        }, () -> {
            snapshotEntered.countDown();
            try {
                if (!releaseSnapshot.await(5, TimeUnit.SECONDS)) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        AtomicReference<OverviewService.Overview> built = new AtomicReference<>();
        AtomicReference<Throwable> buildError = new AtomicReference<>();
        Thread builder = new Thread(() -> {
            try {
                built.set(service.getOverview("w", "d:dim"));
            } catch (Throwable t) {
                buildError.set(t);
            }
        });
        builder.start();
        assertTrue(snapshotEntered.await(5, TimeUnit.SECONDS), "builder should pause inside the snapshot");

        Thread uploader = new Thread(() -> {
            store.applyUpdates("w", "d:dim",
                    List.of(new RegionStore.ChunkUpdate(0, 0, solidPixels(0xff0000ff))), 2L);
            uploadCommitted.countDown();
        });
        uploader.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (uploader.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.BLOCKED, uploader.getState(),
                "same-dimension upload must block on the snapshot's dimension lock");
        assertEquals(1, uploadCommitted.getCount(), "upload must not commit while the snapshot is paused");

        releaseSnapshot.countDown();
        uploader.join(5_000);
        builder.join(5_000);
        assertEquals(0, uploadCommitted.getCount(), "upload should commit after the snapshot finishes");
        assertNull(buildError.get());
        assertNotNull(built.get());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(built.get().png()));
        assertEquals(0xffff0000, image.getRGB(0, 0), "snapshot must use the pre-upload pixels");
        assertEquals(0, service.activeRevisionCountForTest());
    }
}
