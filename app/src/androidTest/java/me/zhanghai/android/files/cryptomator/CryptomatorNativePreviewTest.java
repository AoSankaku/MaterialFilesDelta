package me.zhanghai.android.files.cryptomator;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.ProxyFileDescriptorCallback;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.test.InstrumentationTestCase;
import android.view.WindowManager;

import org.cryptomator.cryptolib.api.Cryptor;
import org.cryptomator.cryptolib.api.CryptorProvider;
import org.cryptomator.cryptolib.api.Masterkey;
import org.cryptomator.cryptolib.common.EncryptingReadableByteChannel;
import com.google.common.io.BaseEncoding;
import org.deltavault.core.RemoteStore;
import org.deltavault.core.VaultSession;
import org.deltavault.core.VaultStream;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;
import me.zhanghai.android.files.viewer.video.VideoPlaybackView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Real PDF, image, and libVLC decoding through authenticated, private descriptors. */
public final class CryptomatorNativePreviewTest extends InstrumentationTestCase {
    private static final int FIXTURE_GREEN = Color.rgb(20, 170, 40);
    private static final int FIXTURE_RED = Color.rgb(230, 26, 26);
    private static final int FIXTURE_BLUE = Color.rgb(26, 26, 230);
    private CryptomatorActivity activity;
    private Fixture fixture;

    public void testImagesAndPdfAreIsolatedAndLockRevokesSources() throws Exception {
        start();
        Map<String, String> baseline = snapshot(activity);
        try {
            int imageNumber = 0;
            for (String name : new String[] {"image.png", "image.jpg", "image.webp", "image.avif"}) {
                Handle handle = open(name);
                assertNull("still images must use ReadFile input", handle.stream);
                assertEquals("still images must not use seekable stream reads", 0, fixture.store.openReaderCount.get());
                assertEquals("still image must use one bounded ReadFile", ++imageNumber, fixture.store.getCount.get());
                awaitImage(handle, FIXTURE_GREEN);
                verifyIsolation(handle);
                assertAllZero("parent encoded image was retained: " + name, handle.encoded);
                assertRevoked(handle);
                Bitmap first = currentImage(handle);
                getInstrumentation().runOnMainSync(() -> handle.preview.setForeground(false));
                assertTrue("background image was not recycled", first.isRecycled());
                assertNull(currentImage(handle));
                getInstrumentation().runOnMainSync(() -> handle.preview.setForeground(true));
                awaitImage(handle, FIXTURE_GREEN);
                Bitmap rerendered = currentImage(handle);
                close(handle);
                assertTrue("dismissed image was not recycled", rerendered.isRecycled());
                assertEquals("preview persisted image data", baseline, snapshot(activity));
                assertFalse("unexpected image failure", failureSent(handle.preview));
            }
            int getsBeforePdf = fixture.store.getCount.get();
            int readersBeforePdf = fixture.store.openReaderCount.get();
            Handle pdf = open("pages.pdf");
            assertNotNull("PDF must use the authenticated seekable stream", pdf.stream);
            assertEquals("PDF route must not call read()", getsBeforePdf, fixture.store.getCount.get());
            assertEquals("PDF route must open one reader", readersBeforePdf + 1, fixture.store.openReaderCount.get());
            awaitImage(pdf, FIXTURE_RED);
            verifyIsolation(pdf);
            AtomicReference<String> pageText = new AtomicReference<>();
            getInstrumentation().runOnMainSync(() -> {
                pageText.set(pdf.preview.pageCount.getText().toString());
                assertFalse(pdf.preview.previous.isEnabled());
                assertTrue(pdf.preview.next.isEnabled());
                pdf.preview.next.performClick();
            });
            assertEquals("1 / 2", pageText.get());
            awaitImage(pdf, FIXTURE_BLUE);
            getInstrumentation().runOnMainSync(() -> {
                assertEquals("2 / 2", pdf.preview.pageCount.getText().toString());
                assertFalse(pdf.preview.next.isEnabled());
                pdf.preview.previous.performClick();
            });
            awaitImage(pdf, FIXTURE_RED);
            Bitmap finalPage = currentImage(pdf);
            lock();
            assertRevoked(pdf);
            assertTrue("lock did not recycle page", finalPage.isRecycled());
            await("session key was not destroyed", () -> fixture.key.isDestroyed());
            assertNull(field(activity, "session"));
            assertFalse(failureSent(pdf.preview));
            assertEquals("preview persisted PDF data", baseline, snapshot(activity));
        } finally { finish(); }
    }

    public void testMalformedDocumentsFailAndWipeTheirSources() throws Exception {
        start();
        Map<String, String> baseline = snapshot(activity);
        try {
            for (String name : new String[] {"broken.avif", "broken.pdf"}) {
                Handle handle = open(name);
                await("malformed document was not rejected: " + name, () -> failureSent(handle.preview));
                assertTrue("failure callback was not recorded", failureSent(handle.preview));
                assertNull(currentImage(handle));
                assertRevoked(handle);
                if (handle.encoded != null) assertAllZero("malformed image bytes were retained", handle.encoded);
                close(handle);
                assertFalse("document parser revoked unrelated vault key", fixture.key.isDestroyed());
            }
            assertEquals("malformed preview wrote app data", baseline, snapshot(activity));
        } finally { finish(); }
    }

    private void start() throws Exception {
        Intent intent = CryptomatorActivity.createIntent(getInstrumentation().getTargetContext(),
                java8.nio.file.Paths.get("/storage/emulated/0/Documents/cryptomator-native-preview-test"));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        activity = (CryptomatorActivity) getInstrumentation().startActivitySync(intent);
        fixture = new Fixture(getInstrumentation().getContext());
        setField(activity, "session", fixture.session);
    }

    public void testLibVlcPlaysAndSeeksEncryptedVideoWithoutPlaintextFiles() throws Exception {
        start();
        AtomicReference<LibVLC> library = new AtomicReference<>();
        AtomicReference<MediaPlayer> player = new AtomicReference<>();
        AtomicReference<SecureVideoSource> source = new AtomicReference<>();
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean videoOutput = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();
        VaultStream stream = fixture.session.openStream(fixture.nodes.get("outside-preview.mp4"));
        try {
            getInstrumentation().runOnMainSync(() -> {
                library.set(new LibVLC(activity, new java.util.ArrayList<>(List.of("--no-video-title-show", "--no-audio"))));
                player.set(new MediaPlayer(library.get()));
                VLCVideoLayout layout = new VLCVideoLayout(activity);
                AlertDialog window = new AlertDialog.Builder(activity).setView(layout).create();
                dialog.set(window);
                window.show();
                window.getWindow().setLayout(-1, -1);
                window.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                player.get().attachViews(layout, null, false, true);
                player.get().setEventListener(event -> {
                    if (event.type == MediaPlayer.Event.Vout && event.getVoutCount() > 0) videoOutput.set(true);
                    if (event.type == MediaPlayer.Event.EncounteredError) failed.set(true);
                });
            });
            Map<String, String> baseline = snapshot(activity);
            source.set(new SecureVideoSource(activity, stream));
            getInstrumentation().runOnMainSync(() -> {
                Media media = new Media(library.get(), source.get().getDescriptor().getFileDescriptor());
                media.addOption(":input-repeat=-1");
                player.get().setMedia(media);
                media.release();
                player.get().play();
            });
            await("libVLC did not decode the authenticated video stream", () -> videoOutput.get() || failed.get());
            assertFalse("libVLC failed to decode vault video", failed.get());
            java.util.concurrent.atomic.AtomicBoolean seekable = new java.util.concurrent.atomic.AtomicBoolean();
            await("vault video did not become seekable", () -> {
                getInstrumentation().runOnMainSync(() -> seekable.set(player.get().isSeekable() && player.get().getLength() > 0));
                return seekable.get();
            });
            AtomicReference<Long> seekTarget = new AtomicReference<>();
            getInstrumentation().runOnMainSync(() -> {
                player.get().pause();
                seekTarget.set(player.get().getLength() / 2);
                player.get().setTime(seekTarget.get());
            });
            java.util.concurrent.atomic.AtomicBoolean sought = new java.util.concurrent.atomic.AtomicBoolean();
            await("libVLC could not seek the vault descriptor", () -> {
                getInstrumentation().runOnMainSync(() -> sought.set(Math.abs(player.get().getTime() - seekTarget.get()) < 300));
                return sought.get();
            });
            assertEquals("vault video persisted plaintext app files", baseline, snapshot(activity));
            fixture.session.close();
            try { stream.size(); fail("locked video stream remained readable"); }
            catch (IOException expected) { }
            source.get().close();
            PreviewSource proxy = (PreviewSource) field(source.get(), "source");
            ProxyFileDescriptorCallback callback = (ProxyFileDescriptorCallback) field(proxy, "callback");
            byte[] output = new byte[16];
            Arrays.fill(output, (byte) 0x7d);
            try { callback.onRead(0, output.length, output); fail("closed video returned plaintext"); }
            catch (ErrnoException expected) { assertEquals(OsConstants.EBADF, expected.errno); }
            assertAllZero("revoked video read retained plaintext", output);
        } finally {
            getInstrumentation().runOnMainSync(() -> {
                if (player.get() != null) {
                    player.get().setEventListener(null);
                    player.get().stop();
                    player.get().detachViews();
                    player.get().release();
                }
                if (dialog.get() != null) dialog.get().dismiss();
                if (library.get() != null) library.get().release();
            });
            if (source.get() != null) source.get().close();
            stream.close();
            finish();
        }
    }

    public void testOrdinaryVideoPinchAndBackgroundRelease() throws Exception {
        start();
        File ordinary = new File(activity.getFilesDir(), "native-libvlc-test.mp4");
        AtomicReference<VideoPlaybackView> video = new AtomicReference<>();
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        try {
            try (InputStream input = getInstrumentation().getContext().getAssets().open("outside-preview.mp4");
                 java.io.OutputStream output = new java.io.FileOutputStream(ordinary)) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
            }
            getInstrumentation().runOnMainSync(() -> {
                VideoPlaybackView view = new VideoPlaybackView(activity);
                video.set(view);
                AlertDialog window = new AlertDialog.Builder(activity).setView(view).create();
                dialog.set(window);
                window.show();
                window.getWindow().setLayout(-1, -1);
                view.open(java8.nio.file.Paths.get(ordinary.getAbsolutePath()));
                view.setActive(true);
            });
            java.util.concurrent.atomic.AtomicBoolean playing = new java.util.concurrent.atomic.AtomicBoolean();
            await("ordinary libVLC video did not play", () -> {
                getInstrumentation().runOnMainSync(() -> playing.set(video.get().isPlaying()));
                return playing.get();
            });
            java.util.concurrent.atomic.AtomicBoolean laidOut = new java.util.concurrent.atomic.AtomicBoolean();
            await("video TextureView was not laid out", () -> {
                getInstrumentation().runOnMainSync(() -> {
                    android.view.TextureView texture = findTexture(video.get());
                    laidOut.set(texture != null && texture.getWidth() > 0 && texture.getHeight() > 0);
                });
                return laidOut.get();
            });
            AtomicReference<Throwable> gestureFailure = new AtomicReference<>();
            getInstrumentation().runOnMainSync(() -> {
                try {
                    android.view.TextureView texture = findTexture(video.get());
                    assertNotNull("video must use a TextureView for pinch zoom", texture);
                    long down = SystemClock.uptimeMillis();
                    float x = texture.getWidth() / 2f;
                    float y = texture.getHeight() / 2f;
                    float initial = texture.getWidth() * 0.2f;
                    sendTouch(texture, down, down, android.view.MotionEvent.ACTION_DOWN, x - initial, y, 0, 0, false);
                    sendTouch(texture, down, down + 20,
                            android.view.MotionEvent.ACTION_POINTER_DOWN | (1 << android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                            x - initial, y, x + initial, y, true);
                    sendTouch(texture, down, down + 80, android.view.MotionEvent.ACTION_MOVE,
                            x - texture.getWidth() * 0.3f, y, x + texture.getWidth() * 0.3f, y, true);
                    sendTouch(texture, down, down + 140, android.view.MotionEvent.ACTION_MOVE,
                            x - texture.getWidth() * 0.4f, y, x + texture.getWidth() * 0.4f, y, true);
                    float enlarged = texture.getWidth() * 0.45f;
                    sendTouch(texture, down, down + 180, android.view.MotionEvent.ACTION_MOVE,
                            x - enlarged, y, x + enlarged, y, true);
                    sendTouch(texture, down, down + 200,
                            android.view.MotionEvent.ACTION_POINTER_UP | (1 << android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                            x - enlarged, y, x + enlarged, y, true);
                    sendTouch(texture, down, down + 220, android.view.MotionEvent.ACTION_UP, x - enlarged, y, 0, 0, false);
                    assertNotNull("TextureView touch listener was not installed", field(video.get(), "textureView"));
                    assertTrue("pinch did not enlarge video (width=" + texture.getWidth() + ")",
                            ((Float) field(video.get(), "zoomScale")) > 1f);
                    Object descriptor = field(video.get(), "sourceDescriptor");
                    assertNotNull(descriptor);
                    video.get().setActive(false);
                    assertNull("background page retained a decoder", field(video.get(), "mediaPlayer"));
                    assertNull("background page retained a source", field(video.get(), "sourceDescriptor"));
                    try {
                        ((android.os.ParcelFileDescriptor) descriptor).getFd();
                        fail("background source descriptor remained open");
                    } catch (IllegalStateException expected) { }
                } catch (Throwable failure) { gestureFailure.set(failure); }
            });
            if (gestureFailure.get() instanceof Error error) throw error;
            if (gestureFailure.get() instanceof Exception exception) throw exception;
        } finally {
            getInstrumentation().runOnMainSync(() -> {
                if (video.get() != null) video.get().releasePlayback();
                if (dialog.get() != null) dialog.get().dismiss();
            });
            ordinary.delete();
            finish();
        }
    }

    public void testOrdinaryVideoCanSeekAndRestartAfterEndReached() throws Exception {
        start();
        File ordinary = new File(activity.getFilesDir(), "native-eof-test.mp4");
        VideoHarness harness = null;
        try {
            copyAsset("outside-preview.mp4", ordinary);
            harness = openVideo(java8.nio.file.Paths.get(ordinary.getAbsolutePath()));
            assertEofSeekAndReplay(harness.video);
        } finally {
            releaseVideo(harness);
            ordinary.delete();
            finish();
        }
    }

    public void testCryptomatorVideoCanSeekAndRestartAfterEndReached() throws Exception {
        start();
        VideoHarness harness = null;
        try {
            harness = openVideo(fixture.mountVideo());
            assertEofSeekAndReplay(harness.video);
        } finally {
            releaseVideo(harness);
            finish();
        }
    }

    private void assertEofSeekAndReplay(VideoPlaybackView video) throws Exception {
        await("video did not prepare and start", () -> {
            PlaybackSnapshot state = playbackSnapshot(video);
            return state.prepared && state.durationMs > 0 && state.playing;
        });
        long durationMs = playbackSnapshot(video).durationMs;
        assertTrue("finite video fixture should be short enough for an EOF regression test", durationMs < 60_000);
        setPlaybackRate(video, 1.25f);
        await("native player did not apply the selected playback rate", () ->
                nearRate(playbackSnapshot(video).playerRate, 1.25f));

        awaitVideoEof(video, "video did not reach its natural end");
        SeekTarget seekTarget = seekBarToMiddle(video);
        await("seek from EOF did not resume near the selected middle position", () -> {
            PlaybackSnapshot state = playbackSnapshot(video);
            return state.prepared && state.playing
                    && near(state.playerTimeMs, seekTarget.positionMs, seekTarget.toleranceMs)
                    && nearRate(state.playerRate, 1.25f);
        });
        PlaybackSnapshot afterSeek = playbackSnapshot(video);
        assertTrue("EOF seek restarted at the wrong position: " + afterSeek.playerTimeMs,
                near(afterSeek.playerTimeMs, seekTarget.positionMs, seekTarget.toleranceMs));
        assertTrue("native player lost its selected rate after EOF seek: " + afterSeek.playerRate,
                nearRate(afterSeek.playerRate, 1.25f));
        await("video time did not advance after seeking from EOF", () -> {
            PlaybackSnapshot state = playbackSnapshot(video);
            return state.playing && state.playerTimeMs >= afterSeek.playerTimeMs + 150;
        });

        awaitVideoEof(video, "video did not reach EOF again after the seek");
        getInstrumentation().runOnMainSync(() -> {
            try {
                android.widget.ImageButton playPause =
                        (android.widget.ImageButton) field(video, "playPauseButton");
                assertTrue("play/pause button was not clickable", playPause.performClick());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        await("play button at EOF did not restart from zero", () -> {
            PlaybackSnapshot state = playbackSnapshot(video);
            return state.prepared && state.playing && state.playerTimeMs >= 0
                    && state.playerTimeMs <= seekTarget.toleranceMs && nearRate(state.playerRate, 1.25f);
        });
        PlaybackSnapshot afterRestart = playbackSnapshot(video);
        assertTrue("EOF play did not restart near zero: " + afterRestart.playerTimeMs,
                afterRestart.playerTimeMs <= seekTarget.toleranceMs);
        assertTrue("native player lost its selected rate after EOF play: " + afterRestart.playerRate,
                nearRate(afterRestart.playerRate, 1.25f));
        await("video time did not advance after pressing play at EOF", () -> {
            PlaybackSnapshot state = playbackSnapshot(video);
            return state.playing && state.playerTimeMs >= afterRestart.playerTimeMs + 150;
        });
    }

    private void awaitVideoEof(VideoPlaybackView video, String message) {
        await(message, () -> {
            PlaybackSnapshot state = playbackSnapshot(video);
            return state.prepared && state.durationMs > 0 && !state.playing
                    && state.seekProgress == state.seekMax;
        });
    }

    private SeekTarget seekBarToMiddle(VideoPlaybackView video) throws Exception {
        AtomicReference<SeekTarget> result = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            try {
                android.widget.SeekBar seekBar = (android.widget.SeekBar) field(video, "seekBar");
                assertTrue("video seek bar has no touch area", seekBar.getWidth() > 0 && seekBar.getHeight() > 0);
                assertEquals("seek bar must be at EOF before the regression seek", seekBar.getMax(), seekBar.getProgress());
                int targetProgress = seekBar.getMax() / 2;
                long duration = video.getPlaybackInfo().getDurationMs();
                assertTrue("video duration was not retained at EOF", duration > 0);
                long targetPosition = duration * targetProgress / seekBar.getMax();
                long tolerance = positionTolerance(duration);
                assertTrue("middle seek tolerance would include restarting from zero",
                        targetPosition - tolerance > 0);
                android.graphics.Rect thumb = seekBar.getThumb().getBounds();
                float startX = thumb.exactCenterX();
                float targetX = seekBar.getPaddingLeft()
                        + (seekBar.getWidth() - seekBar.getPaddingLeft() - seekBar.getPaddingRight())
                        * (targetProgress / (float) seekBar.getMax());
                float y = thumb.exactCenterY();
                long downTime = SystemClock.uptimeMillis();
                dispatchSeekTouch(seekBar, downTime, downTime,
                        android.view.MotionEvent.ACTION_DOWN, startX, y);
                dispatchSeekTouch(seekBar, downTime, downTime + 30,
                        android.view.MotionEvent.ACTION_MOVE, targetX, y);
                dispatchSeekTouch(seekBar, downTime, downTime + 60,
                        android.view.MotionEvent.ACTION_UP, targetX, y);
                result.set(new SeekTarget(targetPosition, tolerance));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        return result.get();
    }

    private static void dispatchSeekTouch(android.widget.SeekBar seekBar, long downTime, long eventTime,
                                          int action, float x, float y) {
        android.view.MotionEvent event = android.view.MotionEvent.obtain(
                downTime, eventTime, action, x, y, 0);
        try {
            assertTrue("seek bar did not handle a user touch", seekBar.dispatchTouchEvent(event));
        } finally {
            event.recycle();
        }
    }

    private PlaybackSnapshot playbackSnapshot(VideoPlaybackView video) {
        AtomicReference<PlaybackSnapshot> result = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            try {
                android.widget.SeekBar seekBar = (android.widget.SeekBar) field(video, "seekBar");
                Object playerValue = field(video, "mediaPlayer");
                org.videolan.libvlc.MediaPlayer player =
                        (org.videolan.libvlc.MediaPlayer) playerValue;
                result.set(new PlaybackSnapshot(video.isPlaying(), (boolean) field(video, "hasPrepared"),
                        video.getPlaybackInfo().getDurationMs(), player == null ? -1 : player.getTime(),
                        player == null ? -1 : player.getRate(), seekBar.getProgress(), seekBar.getMax()));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        return result.get();
    }

    private static boolean near(long actual, long expected, long tolerance) {
        return actual >= expected - tolerance && actual <= expected + tolerance;
    }

    private static boolean nearRate(float actual, float expected) {
        return Math.abs(actual - expected) <= 0.03f;
    }

    private static long positionTolerance(long durationMs) {
        return Math.max(100, Math.min(350, durationMs / 8));
    }

    private void setPlaybackRate(VideoPlaybackView video, float rate) {
        getInstrumentation().runOnMainSync(() -> {
            try {
                Method method = video.getClass().getDeclaredMethod("setPlaybackRate", float.class);
                method.setAccessible(true);
                method.invoke(video, rate);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private VideoHarness openVideo(java8.nio.file.Path path) {
        AtomicReference<VideoPlaybackView> video = new AtomicReference<>();
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            VideoPlaybackView view = new VideoPlaybackView(activity);
            video.set(view);
            AlertDialog window = new AlertDialog.Builder(activity).setView(view).create();
            dialog.set(window);
            window.show();
            window.getWindow().setLayout(-1, -1);
            view.open(path);
            view.setActive(true);
        });
        return new VideoHarness(video.get(), dialog.get());
    }

    private void releaseVideo(VideoHarness harness) {
        if (harness == null) return;
        getInstrumentation().runOnMainSync(() -> {
            harness.video.releasePlayback();
            harness.dialog.dismiss();
        });
    }

    private void copyAsset(String assetName, File destination) throws IOException {
        try (InputStream input = getInstrumentation().getContext().getAssets().open(assetName);
             java.io.OutputStream output = new java.io.FileOutputStream(destination)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
        }
    }

    private static android.view.TextureView findTexture(android.view.View view) {
        if (view instanceof android.view.TextureView texture) return texture;
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                android.view.TextureView texture = findTexture(group.getChildAt(i));
                if (texture != null) return texture;
            }
        }
        return null;
    }

    private static void sendTouch(android.view.TextureView view, long down, long time, int action,
                                  float firstX, float firstY, float secondX, float secondY, boolean twoPointers) {
        int count = twoPointers ? 2 : 1;
        android.view.MotionEvent.PointerProperties[] properties = new android.view.MotionEvent.PointerProperties[count];
        android.view.MotionEvent.PointerCoords[] coordinates = new android.view.MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new android.view.MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = android.view.MotionEvent.TOOL_TYPE_FINGER;
            coordinates[i] = new android.view.MotionEvent.PointerCoords();
            coordinates[i].x = i == 0 ? firstX : secondX;
            coordinates[i].y = i == 0 ? firstY : secondY;
            coordinates[i].pressure = 1f;
            coordinates[i].size = 1f;
        }
        android.view.MotionEvent event = android.view.MotionEvent.obtain(down, time, action, count,
                properties, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { view.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    private Handle open(String name) throws Exception {
        VaultSession.Node node = fixture.nodes.get(name);
        boolean pdf = name.endsWith(".pdf");
        VaultStream stream = pdf ? fixture.session.openStream(node) : null;
        VaultSession.ReadFile image = pdf ? null : fixture.session.read(node);
        AutoCloseable input = pdf ? stream : image;
        AtomicReference<Handle> result = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            invoke(activity, "previewDocument", new Class<?>[]{VaultSession.Node.class, AutoCloseable.class}, node, input);
            try {
                DocumentPreview preview = (DocumentPreview) field(activity, "document");
                ProxyFileDescriptorCallback callback = (ProxyFileDescriptorCallback) field(preview.source, "callback");
                AlertDialog dialog = (AlertDialog) field(activity, "documentDialog");
                result.set(new Handle(preview, dialog, stream, callback, image == null ? null : image.bytes));
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        return result.get();
    }

    private void verifyIsolation(Handle handle) {
        int uid = handle.preview.rendererUid;
        assertTrue("decoder shares the key-owning app UID", uid > 0 && uid != Process.myUid());
        assertTrue("decoder UID is not isolated", uid % 100_000 >= 90_000);
        assertEquals("decoder has INTERNET permission", PackageManager.PERMISSION_DENIED,
                activity.checkPermission(Manifest.permission.INTERNET, -1, uid));
        assertTrue((handle.dialog.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        getInstrumentation().runOnMainSync(() -> {
            assertTrue("preview has no visible image area", handle.preview.image.getWidth() > 0 && handle.preview.image.getHeight() > 0);
        });
    }

    private void awaitImage(Handle handle, int expected) {
        long deadline = SystemClock.uptimeMillis() + 25_000;
        AtomicReference<String> diagnostic = new AtomicReference<>("no callback");
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicReference<Boolean> correct = new AtomicReference<>(false);
            getInstrumentation().runOnMainSync(() -> {
                Bitmap bitmap = handle.preview.image.currentImage();
                diagnostic.set("uid=" + handle.preview.rendererUid + ", status=" + handle.preview.status.getText()
                        + ", failed=" + failureSent(handle.preview) + ", bitmap=" + bitmap);
                if (bitmap == null || bitmap.isRecycled()) return;
                int actual = bitmap.getPixel(bitmap.getWidth() / 2, bitmap.getHeight() / 2);
                diagnostic.set(diagnostic.get() + ", actual=" + Integer.toHexString(actual)
                        + ", expected=" + Integer.toHexString(expected));
                correct.set(Math.abs(Color.red(actual) - Color.red(expected)) < 30
                        && Math.abs(Color.green(actual) - Color.green(expected)) < 30
                        && Math.abs(Color.blue(actual) - Color.blue(expected)) < 30);
            });
            if (correct.get()) return;
            if (failureSent(handle.preview)) break;
            SystemClock.sleep(50);
        }
        fail("Native preview pixels: " + diagnostic.get());
    }

    private Bitmap currentImage(Handle handle) {
        AtomicReference<Bitmap> result = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> result.set(handle.preview.image.currentImage()));
        return result.get();
    }

    private void assertRevoked(Handle handle) throws Exception {
        if (handle.stream != null) {
            try { handle.stream.size(); fail("closed PDF stream remained readable"); }
            catch (IOException expected) { }
        }
        try { handle.callback.onGetSize(); fail("closed preview descriptor retained its size"); }
        catch (ErrnoException expected) { assertEquals(OsConstants.EBADF, expected.errno); }
        byte[] output = new byte[16];
        Arrays.fill(output, (byte) 0x7d);
        try { handle.callback.onRead(0, output.length, output); fail("closed descriptor returned plaintext"); }
        catch (ErrnoException expected) { assertEquals(OsConstants.EBADF, expected.errno); }
        assertAllZero("failed read retained output", output);
    }

    private void close(Handle handle) {
        getInstrumentation().runOnMainSync(() -> {
            handle.dialog.dismiss();
        });
        getInstrumentation().waitForIdleSync();
    }

    private void lock() {
        getInstrumentation().runOnMainSync(() -> {
            try {
                Method method = CryptomatorActivity.class.getDeclaredMethod("lock", boolean.class, boolean.class);
                method.setAccessible(true);
                method.invoke(activity, false, false);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    private void finish() {
        if (fixture != null) fixture.unmount();
        if (activity != null) {
            lock();
            getInstrumentation().runOnMainSync(activity::finish);
        }
        if (fixture != null) fixture.session.close();
    }

    private void await(String message, Condition condition) {
        long deadline = SystemClock.uptimeMillis() + 25_000;
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition.ok()) return;
            SystemClock.sleep(50);
        }
        assertTrue(message, condition.ok());
    }

    private interface Condition { boolean ok(); }

    private static boolean failureSent(DocumentPreview preview) {
        try { return (boolean) field(preview, "failureSent"); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    private static void invoke(Object target, String name, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Method method = target.getClass().getDeclaredMethod(name, parameterTypes);
            method.setAccessible(true);
            method.invoke(target, arguments);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static void assertAllZero(String message, byte[] bytes) {
        for (byte value : bytes) if (value != 0) fail(message);
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static Map<String, String> snapshot(Context context) {
        Map<String, String> result = new TreeMap<>();
        snapshotTree(context.getFilesDir(), "files", result);
        snapshotTree(context.getCacheDir(), "cache", result);
        snapshotTree(context.getNoBackupFilesDir(), "noBackup", result);
        return result;
    }

    private static void snapshotTree(File file, String path, Map<String, String> result) {
        if (!file.exists()) return;
        // AndroidX ProfileVerifier asynchronously stores a fixed-size compilation metadata marker.
        if ("files/profileInstalled".equals(path)) return;
        // WebView can allocate its browser metrics buffer while the test is running.
        if ("noBackup/.webview/BrowserMetrics-spare.pma".equals(path)) return;
        result.put(path, file.isDirectory() ? "dir" : Long.toString(file.length()));
        File[] children = file.listFiles();
        if (children != null) for (File child : children) snapshotTree(child, path + "/" + child.getName(), result);
    }

    private record Handle(DocumentPreview preview, AlertDialog dialog, VaultStream stream,
                          ProxyFileDescriptorCallback callback, byte[] encoded) { }

    private record VideoHarness(VideoPlaybackView video, AlertDialog dialog) { }

    private record PlaybackSnapshot(boolean playing, boolean prepared, long durationMs, long playerTimeMs,
                                    float playerRate,
                                    int seekProgress, int seekMax) { }

    private record SeekTarget(long positionMs, long toleranceMs) { }

    private static final class Fixture {
        final Masterkey key = Masterkey.generate(new SecureRandom());
        final Cryptor cryptor = CryptorProvider.forScheme(CryptorProvider.Scheme.SIV_CTRMAC).provide(key, new SecureRandom());
        final FixtureStore store = new FixtureStore();
        final VaultSession session;
        final Map<String, VaultSession.Node> nodes = new LinkedHashMap<>();
        CryptomatorSessions.Entry mountedEntry;

        Fixture(Context context) throws Exception {
            for (String name : new String[] {"image.png", "image.jpg", "image.webp", "image.avif", "pages.pdf", "broken.avif", "broken.pdf", "outside-preview.mp4"}) {
                byte[] clear;
                if (name.startsWith("broken")) clear = new byte[] {1, 2, 3, 4, 5, 6, 7};
                else try (InputStream input = context.getAssets().open(name)) { clear = readSmallAsset(input); }
                try { store.files.put(name, encrypt(clear)); }
                finally { Arrays.fill(clear, (byte) 0); }
            }
            String rootHash = cryptor.fileNameCryptor().hashDirectoryId("");
            String encryptedVideoName = cryptor.fileNameCryptor().encryptFilename(
                    BaseEncoding.base64Url(), "outside-preview.mp4", new byte[0]) + ".c9r";
            String encryptedVideoPath = "d/" + rootHash.substring(0, 2) + "/" + rootHash.substring(2)
                    + "/" + encryptedVideoName;
            store.files.put(encryptedVideoPath,
                    Arrays.copyOf(store.files.get("outside-preview.mp4"), store.files.get("outside-preview.mp4").length));
            Constructor<VaultSession> constructor = VaultSession.class.getDeclaredConstructor(RemoteStore.class, Masterkey.class, Cryptor.class, int.class);
            constructor.setAccessible(true);
            session = constructor.newInstance(store, key, cryptor, 220);
            Constructor<VaultSession.Node> node = VaultSession.Node.class.getDeclaredConstructor(VaultSession.class, String.class,
                    String.class, boolean.class, String.class, String.class, String.class, String.class, Long.class);
            node.setAccessible(true);
            for (String name : store.files.keySet()) {
                nodes.put(name, node.newInstance(session, name, name, false, null, name, "", name, null));
            }
        }

        java8.nio.file.Path mountVideo() {
            java8.nio.file.Path vaultRoot = java8.nio.file.Paths.get(
                    "/storage/emulated/0/Documents/cryptomator-native-preview-vault-test");
            String rootKey = vaultRoot.toAbsolutePath().normalize().toUri().toString();
            mountedEntry = new CryptomatorSessions.Entry(rootKey, rootKey,
                    session, null, null, null, 220, new Handler(Looper.getMainLooper()),
                    SystemClock::elapsedRealtime,
                    ignored -> { }, ignored -> { });
            return CryptomatorFileSystemProvider.INSTANCE.mount(vaultRoot, mountedEntry)
                    .resolve("outside-preview.mp4");
        }

        void unmount() {
            if (mountedEntry != null) {
                CryptomatorFileSystemProvider.INSTANCE.unmount(mountedEntry);
                mountedEntry = null;
            }
        }

        private static byte[] readSmallAsset(InputStream input) throws IOException {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            try {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 1024 * 1024) throw new IOException("Oversized fixture");
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            } finally { Arrays.fill(buffer, (byte) 0); }
        }

        private byte[] encrypt(byte[] clear) throws IOException {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] scratch = new byte[4096];
            try (ReadableByteChannel channel = new EncryptingReadableByteChannel(Channels.newChannel(new ByteArrayInputStream(clear)), cryptor)) {
                ByteBuffer buffer = ByteBuffer.wrap(scratch);
                while (true) {
                    buffer.clear();
                    int count = channel.read(buffer);
                    if (count < 0) break;
                    if (count > 0) output.write(scratch, 0, count);
                }
                return output.toByteArray();
            } finally { Arrays.fill(scratch, (byte) 0); }
        }
    }

    private static final class FixtureStore implements RemoteStore {
        final Map<String, byte[]> files = new LinkedHashMap<>();
        final AtomicInteger getCount = new AtomicInteger();
        final AtomicInteger openReaderCount = new AtomicInteger();
        volatile boolean closed;
        @Override public Blob get(String path, int maxBytes) throws IOException {
            getCount.incrementAndGet();
            byte[] bytes = files.get(path);
            if (closed || bytes == null || bytes.length > maxBytes) throw new IOException("Fixture unavailable");
            return new Blob(Arrays.copyOf(bytes, bytes.length), "\"fixture\"");
        }
        @Override public Reader openReader(String path) throws IOException {
            openReaderCount.incrementAndGet();
            byte[] bytes = files.get(path);
            if (closed || bytes == null) throw new IOException("Fixture unavailable");
            return new Reader() {
                boolean released;
                @Override public long size() { return bytes.length; }
                @Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
                    if (released || closed) throw new IOException("Closed");
                    RemoteStore.checkRange(bytes.length, position, destination, offset, length);
                    System.arraycopy(bytes, (int) position, destination, offset, length);
                }
                @Override public void close() { released = true; }
            };
        }
        @Override public List<Entry> list(String path) throws IOException {
            if (closed) throw new IOException("Fixture unavailable");
            String prefix = path.isEmpty() ? "" : path + "/";
            List<Entry> entries = new java.util.ArrayList<>();
            for (String candidate : files.keySet()) {
                if (!candidate.startsWith(prefix)) continue;
                String name = candidate.substring(prefix.length());
                if (!name.isEmpty() && name.indexOf('/') < 0) entries.add(new Entry(candidate, false));
            }
            return entries;
        }
        @Override public void put(String path, byte[] bytes, String etag, boolean createOnly) throws IOException { throw new IOException("Unused"); }
        @Override public void mkdir(String path) throws IOException { throw new IOException("Unused"); }
        @Override public void move(String source, String target) throws IOException { throw new IOException("Unused"); }
        @Override public void close() { closed = true; for (byte[] bytes : files.values()) Arrays.fill(bytes, (byte) 0); }
    }
}
