package app.droppedneedle.mobile;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.SilenceMediaSource;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
@RunWith(AndroidJUnit4.class)
public final class PlaybackFadesTest {
    @Test public void songFadesStayWithTheirAccountAfterAPlayerRestart() {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        Context app = test.getTargetContext();
        String server = "https://fade-test.invalid/", id = "shared-track";
        test.runOnMainSync(() -> {
            ExoPlayer player = new ExoPlayer.Builder(app).build();
            PlaybackFades fades = new PlaybackFades(app, player, () -> null, () -> false);
            try {
                fades.setOwner(server, "fixture-one");
                fades.songTransition(id, "custom", 500, 2000);
                fades.setOwner(server, "fixture-two");
                assertEquals("inherit", fades.songTransition(id, null, 0, 0).optString("mode"));
                fades.release();
                fades = new PlaybackFades(app, player, () -> null, () -> false);
                fades.setOwner(server, "fixture-one");
                assertEquals(2000, fades.songTransition(id, null, 0, 0).optInt("fadeOutMs"));
                fades.songTransition(id, "inherit", 0, 0);
                assertEquals("inherit", fades.songTransition(id, null, 0, 0).optString("mode"));
            } finally {
                fades.release(); player.release();
            }
        });
    }

    @Test public void orderedAlbumSkipsBothBoundaryFadesWithSmartOff() throws Exception {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        Context app = test.getTargetContext();
        SharedPreferences isolated = app.getSharedPreferences("test_album_continuity", Context.MODE_PRIVATE);
        Context preferenceContext = new ContextWrapper(app) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return isolated; }
        };
        JSONObject first = new JSONObject().put("albumId", "album").put("trackNumber", 1).put("duration", 2);
        JSONObject second = new JSONObject().put("albumId", "album").put("trackNumber", 2).put("duration", 2);
        CompletableFuture<Boolean> advanced = new CompletableFuture<>();
        AtomicBoolean shuffled = new AtomicBoolean();
        ExoPlayer[] player = new ExoPlayer[1];
        PlaybackFades[] fades = new PlaybackFades[1];
        try {
            test.runOnMainSync(() -> {
                ExoPlayer audio = player[0] = new ExoPlayer.Builder(app).build();
                fades[0] = new PlaybackFades(preferenceContext, audio, () -> {
                    throw new AssertionError("Natural album joins do not analyze audio");
                }, () -> true, shuffled::get, new PlaybackSound(preferenceContext));
                fades[0].configure(500, 500, false, null);
                audio.setMediaSources(Arrays.asList(
                        new SilenceMediaSource.Factory().setDurationUs(2_000_000).setTag(first).createMediaSource(),
                        new SilenceMediaSource.Factory().setDurationUs(2_000_000).setTag(second).createMediaSource()));
                audio.seekTo(0, 1900);
                assertEquals(1f, audio.getVolume(), .01f);
                shuffled.set(true);
                fades[0].refresh();
                assertEquals(.2f, audio.getVolume(), .01f);
                shuffled.set(false);
                audio.setRepeatMode(Player.REPEAT_MODE_ONE);
                assertEquals(.2f, audio.getVolume(), .01f);
                audio.setRepeatMode(Player.REPEAT_MODE_OFF);
                audio.seekTo(1, 0);
                assertEquals(0f, audio.getVolume(), .01f);
                audio.seekTo(0, 1750);
                audio.addListener(new Player.Listener() {
                    @Override public void onMediaItemTransition(MediaItem item, int reason) {
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            fades[0].refresh();
                            advanced.complete(audio.getVolume() == 1f);
                        }
                    }
                    @Override public void onPlayerError(PlaybackException error) {
                        advanced.completeExceptionally(error);
                    }
                });
                audio.prepare();
                audio.play();
            });
            assertTrue(advanced.get(8, TimeUnit.SECONDS));
        } finally {
            test.runOnMainSync(() -> {
                if (fades[0] != null) fades[0].release();
                if (player[0] != null) player[0].release();
            });
            isolated.edit().clear().commit();
        }
    }

    @Test public void realPlayerRampsUpAndDownAndCanDisableFades() throws Exception {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        Context app = test.getTargetContext();
        SharedPreferences isolated = app.getSharedPreferences("test_track_fades", Context.MODE_PRIVATE);
        Context preferenceContext = new ContextWrapper(app) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return isolated; }
        };
        CompletableFuture<Boolean> full = new CompletableFuture<>(), tail = new CompletableFuture<>();
        ExoPlayer[] player = new ExoPlayer[1];
        PlaybackFades[] fades = new PlaybackFades[1];
        try {
            test.runOnMainSync(() -> {
                player[0] = new ExoPlayer.Builder(app).build();
                ExoPlayer audio = player[0];
                isolated.edit().clear().putInt("milliseconds", 500).commit();
                fades[0] = new PlaybackFades(preferenceContext, audio, () -> null, () -> false);
                assertEquals(500, fades[0].settings().optInt("fadeInMs"));
                assertEquals(500, fades[0].settings().optInt("fadeOutMs"));
                assertEquals(8000, fades[0].settings().optInt("smartMaxMs"));
                audio.addListener(new Player.Listener() {
                    @Override public void onVolumeChanged(float volume) {
                        if (audio.getCurrentPosition() >= 400 && volume >= .98f) full.complete(true);
                        if (full.isDone() && audio.getCurrentPosition() > 1800 && volume <= .4f) tail.complete(true);
                    }
                    @Override public void onPlayerError(PlaybackException error) {
                        full.completeExceptionally(error);
                        tail.completeExceptionally(error);
                    }
                });
                audio.setMediaSource(new SilenceMediaSource.Factory().setDurationUs(2200000L).createMediaSource());
                audio.prepare();
                audio.play();
            });
            assertTrue(full.get(8, TimeUnit.SECONDS));
            assertTrue(tail.get(8, TimeUnit.SECONDS));
            test.runOnMainSync(() -> {
                fades[0].release();
                fades[0] = new PlaybackFades(preferenceContext, player[0], () -> null, () -> false);
                fades[0].configure(0, null, true, 12000);
                assertEquals(500, fades[0].settings().optInt("fadeOutMs"));
                assertFalse(fades[0].settings().has("milliseconds"));
                fades[0].release();
                fades[0] = new PlaybackFades(preferenceContext, player[0], () -> null, () -> false);
                assertEquals(0, fades[0].settings().optInt("fadeInMs"));
                assertEquals(500, fades[0].settings().optInt("fadeOutMs"));
                assertTrue(fades[0].settings().optBoolean("smart"));
                assertEquals(12000, fades[0].settings().optInt("smartMaxMs"));
                fades[0].configure(0, 0, false, null);
                assertEquals(12000, fades[0].settings().optInt("smartMaxMs"));
                assertEquals(1.0f, player[0].getVolume(), 0.001f);
            });
        } finally {
            test.runOnMainSync(() -> {
                if (fades[0] != null) fades[0].release();
                if (player[0] != null) player[0].release();
            });
            isolated.edit().clear().commit();
        }
    }
}
