package com.endif.marginbridge;

import android.app.Notification;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.hardware.usb.UsbManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native playback host: a foreground media service that owns the audio queue,
 * so lock screen, headset buttons and the notification keep working while the
 * Obsidian WebView is suspended. The plugin feeds sentences over /play and
 * polls /state for the highlight position.
 */
public class BridgeService extends Service implements HttpBridge.Routes {
    static final int PORT = 8790;
    static final String ACTION_START = "com.endif.marginbridge.START";
    static final String ACTION_PAUSE = "com.endif.marginbridge.PAUSE";
    static final String ACTION_RESUME = "com.endif.marginbridge.RESUME";
    static final String ACTION_STOP = "com.endif.marginbridge.STOP";
    static final String ACTION_NEXT = "com.endif.marginbridge.NEXT";
    static final String ACTION_PREV = "com.endif.marginbridge.PREV";
    private static final long IDLE_STOP_MS = 5 * 60 * 1000L;

    private static final String CHANNEL = "bridge";
    private static final String PREFS = "bridge";
    private static final String OBSIDIAN_PKG = "md.obsidian";

    private final Object lock = new Object();
    private final List<String> sentences = new ArrayList<>();
    private final List<Integer> markAt = new ArrayList<>();
    private final List<String> markChapter = new ArrayList<>();
    private final Map<Integer, File> prepared = new HashMap<>();
    private final Set<Integer> pending = new HashSet<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService synth = Executors.newFixedThreadPool(2);

    private String bookTitle = "";
    private String bookAuthor = "";
    private String mode = "azure";
    private String azKey = "";
    private final List<String> azKeys = new ArrayList<>();
    private final List<String> azKeyRegions = new ArrayList<>();
    private final List<Integer> azKeySlots = new ArrayList<>();
    private final List<Integer> keyChars = new ArrayList<>();
    // Billing-character threshold per usage slot (0 Azure KEY 1, 1 KEY 2,
    // 2 Google Chirp3, 3 WaveNet); 0 = no limit. Supplied by the plugin.
    private int[] limitChars = new int[] {0, 0, 0, 0};
    private int keyIndex = -1;
    // Round-robin cursor: the next synthesis starts with the other key so two
    // subscriptions share the load instead of the first one doing everything.
    private int keyCursor = 0;
    private String googleKey = "";
    private String googleVoice = "cmn-CN-Chirp3-HD-Aoede";
    private final int[] googleChars = new int[2];
    // Block/offset of every sentence, supplied by the plugin so the exact
    // spot survives a stop even when the sentence text repeats in the book.
    private final List<Integer> unitBlock = new ArrayList<>();
    private final List<Integer> unitOffset = new ArrayList<>();
    private boolean fallbackSystem = false;
    private long cloudRetryAt = 0;
    private volatile int cloudRetryStep = 0;
    private boolean systemSpeaking = false;
    private int utterSeq = 0;
    private int lastUtterDone = -1;
    private boolean chapterSound = true;
    private String lastChapter = "";
    private long chapterSoundAt = 0;
    private long cueUntil = 0;
    // Extra silence after the chapter chime before the next chapter's speech.
    private static final long CUE_GAP_MS = 2000;
    // Length of the generated two-note chime (300+300 notes, 70 gap).
    private static final long TONE_MS = 670;
    private final Runnable cueTick = this::maybePlay;
    private String azRegion = "eastasia";
    private String azVoice = "zh-CN-XiaoxiaoNeural";
    private float rate = 1f;
    private int index = 0;
    private int gen = 0;
    private int balanceStep = 0;
    private String coverTitle = "";
    private Bitmap appIconArt;
    private boolean appIconLoaded = false;
    private Bitmap artBitmap;
    private String artTitle = "";
    // Android 16+ media cards render the session artwork as a full-width
    // background; a square cover would be zoomed and cropped there, so the
    // wide variant matches the narrower (two-card) media widget aspect.
    private Bitmap wideArtBitmap;
    private String wideArtTitle = "";
    private Bitmap wideIdleArt;
    private String cardChapter = "";
    private long lastSkipAt = 0;
    private int lastSkipDir = 0;
    private int errors = 0;
    private int chars = 0;
    private boolean playing = false;
    private boolean paused = false;
    private boolean done = false;
    private String error = "";
    private String vaultPath = "";
    private String bookPath = "";
    private long lastPosWrite = 0;
    private boolean destroyed = false;
    private final Runnable posTick = () -> {
        boolean run;
        synchronized (lock) { run = playing && !paused; }
        if (!run) return;
        scanUsbAudio();
        writePosition(false);
        main.postDelayed(this.posTick, 15000);
    };
    // Headset unplugged / Bluetooth disconnected: pause like every other
    // media app instead of blasting the speaker.
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                main.post(BridgeService.this::pause);
            }
        }
    };
    // Android Auto / wired car audio: unplugging the cable kills the audio
    // path even when a Bluetooth link happens to stay up (some units keep BT
    // connected while shutting down). Any wired output going away pauses.
    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent == null ? null : intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)
                    || UsbManager.ACTION_USB_ACCESSORY_DETACHED.equals(a)) {
                // Only a real USB audio path (car head unit, USB DAC) should
                // pause. A charging cable or a data-only tether never shows up
                // as an output, so its detach leaves playback alone.
                if (System.currentTimeMillis() - lastUsbAudioAt < 120000) {
                    main.post(() -> pause(false));
                }
            }
        }
    };
    // Some ROMs do not send ACTION_AUDIO_BECOMING_NOISY for Bluetooth case /
    // disconnect; the device callback catches the removed output directly.
    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            scanUsbAudio();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            if (removed == null) return;
            boolean wiredRemoved = false;
            boolean wirelessRemoved = false;
            for (AudioDeviceInfo d : removed) {
                int t = d.getType();
                if (isWiredOutput(t)) wiredRemoved = true;
                else if (isExternalOutput(t)) wirelessRemoved = true;
            }
            // Wired/USB removal is physical: pause even if Bluetooth still
            // reports connected, because the audio route is gone.
            if (wiredRemoved) {
                main.post(BridgeService.this::pause);
                return;
            }
            if (!wirelessRemoved) return;
            // Do not pause when another external output is still connected
            // (e.g. unplugging CarPlay USB while Bluetooth remains).
            boolean externalLeft = false;
            try {
                if (audio != null) {
                    for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                        if (isExternalOutput(d.getType())) {
                            externalLeft = true;
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            if (!externalLeft) main.post(BridgeService.this::pause);
        }
    };

    // Remember whether the media stream currently has a USB audio output. Used
    // to decide if a USB detach really killed the sound (car head unit) or was
    // just a charging/data cable that never carried audio.
    private void scanUsbAudio() {
        if (audio == null) return;
        try {
            for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_USB_HEADSET
                        || t == AudioDeviceInfo.TYPE_USB_DEVICE
                        || t == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
                    lastUsbAudioAt = System.currentTimeMillis();
                    return;
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isWiredOutput(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case AudioDeviceInfo.TYPE_DOCK:
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_AUX_LINE:
                return true;
            default:
                return false;
        }
    }

    // Car audio can show up as USB_DEVICE / USB_ACCESSORY / DOCK rather than
    // USB_HEADSET, and some phones expose BLE speakers; treat them all as
    // external outputs that must pause when they go away.
    private static boolean isExternalOutput(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case AudioDeviceInfo.TYPE_DOCK:
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_AUX_LINE:
            case AudioDeviceInfo.TYPE_HEARING_AID:
            case 26: // TYPE_BLE_HEADSET (API 31)
            case 27: // TYPE_BLE_SPEAKER (API 31)
                return true;
            default:
                return false;
        }
    }
    // Standby for half an hour with nothing playing: leave the notification
    // bar too (a foreground service must stop to drop its notification).
    private final Runnable idleStop = () -> {
        boolean idle;
        synchronized (lock) { idle = !playing && !paused; }
        if (!idle) return;
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(1);
        } catch (Exception ignored) {
        }
        stopSelf();
    };
    // Epoch ms from the plugin's bedtime timer; 0 disables it.
    private volatile long stopAt = 0;
    // Per-session safety limit: every playback start (or resume after a long
    // pause) arms this, silently. It stops with its own cue and never shows a
    // countdown in the notification.
    private volatile long autoStopAt = 0;
    private volatile float autoStopHours = 0;
    private final Runnable sleepStop = () -> {
        boolean fire = false;
        boolean auto = false;
        synchronized (lock) {
            long now = System.currentTimeMillis();
            if (stopAt > 0 && now >= stopAt) {
                fire = true;
                stopAt = 0;
            }
            if (autoStopAt > 0 && now >= autoStopAt) {
                fire = true;
                auto = true;
                autoStopAt = 0;
            }
        }
        if (!fire) return;
        if (auto) playLimitTone();
        stopPlayback();
    };
    // Refresh the notification when the whole-minute remaining count changes;
    // SystemUI cannot count down text itself without per-second updates.
    private final Runnable countdownTick = () -> {
        long at = stopAt;
        if (at <= 0) return;
        updateMetadata();
        updateNotification();
        long left = at - System.currentTimeMillis();
        if (left <= 0) return;
        long delay = left % 60000;
        if (delay < 1000) delay = 60000;
        main.postDelayed(this.countdownTick, delay);
    };

    // Independent cloud retry: sentence boundaries alone could leave the OS
    // voice in charge for a long time, so a timer probes the cloud engine
    // even while a system utterance is still speaking.
    private final Runnable cloudRetry = () -> {
        boolean tryNow;
        synchronized (lock) {
            tryNow = fallbackSystem && playing && !done && !paused;
            if (tryNow) {
                fallbackSystem = false;
                cloudRetryAt = 0;
            }
        }
        if (!tryNow) {
            synchronized (lock) {
                if (fallbackSystem && playing && !paused) main.postDelayed(this.cloudRetry, 30000);
            }
            return;
        }
        int i;
        synchronized (lock) { i = index; }
        if (i < sentences.size()) requestSynth(i);
        prefetchAhead();
        main.post(this::maybePlay);
    };

    private void scheduleCloudRetry() {
        long[] ladder = {15000L, 30000L, 60000L, 120000L, 300000L};
        int step = Math.min(Math.max(0, cloudRetryStep), ladder.length - 1);
        cloudRetryAt = System.currentTimeMillis() + ladder[step];
        cloudRetryStep = Math.min(cloudRetryStep + 1, ladder.length);
        main.removeCallbacks(cloudRetry);
        main.postDelayed(cloudRetry, ladder[step]);
    }

    private MediaPlayer player;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private MediaSession session;
    private HttpBridge bridge;
    private PowerManager.WakeLock wakeLock;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private boolean focusHeld = false;
    // Last time a USB audio output existed. A plain charging cable never
    // creates one, so USB data detach events from charging stay harmless.
    private volatile long lastUsbAudioAt = 0;
    // Set when a *transient* focus loss (traffic announcement, navigation
    // prompt, call) paused us, so playback can pick up again afterwards.
    private boolean resumeAfterFocus = false;
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                synchronized (lock) {
                    focusHeld = false;
                    resumeAfterFocus = false;
                }
                main.post(() -> pause(false));
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                // Car head units duck or mute for traffic announcements; a
                // ducked TTS voice is unintelligible and silently advancing
                // through the book is worse, so pause instead.
                synchronized (lock) {
                    focusHeld = false;
                    if (playing && !paused) resumeAfterFocus = true;
                }
                main.post(() -> pause(true));
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                boolean again;
                synchronized (lock) {
                    focusHeld = true;
                    again = resumeAfterFocus;
                    resumeAfterFocus = false;
                }
                if (again) main.post(this::resume);
                break;
            default:
                break;
        }
    };
    private AlarmManager alarm;
    private PendingIntent idleAlarm;
    private static BridgeService current;

    // The alarm fires in Doze where the Handler may be asleep; the receiver
    // asks this before stopping so a playback that started meanwhile lives on.
    static boolean idleNow() {
        BridgeService s = current;
        if (s == null) return true;
        synchronized (s.lock) {
            return !s.playing && !s.paused;
        }
    }

    static String token(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String t = sp.getString("token", null);
        if (t == null || t.length() != 32) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            t = sb.toString();
            sp.edit().putString("token", t).apply();
        }
        return t;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        alarm = (AlarmManager) getSystemService(ALARM_SERVICE);
        vaultPath = getSharedPreferences(PREFS, MODE_PRIVATE).getString("vaultPath", "");
        bookPath = getSharedPreferences(PREFS, MODE_PRIVATE).getString("bookPath", "");
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "marginbridge:playback");
        createChannel();
        initSession();
        bridge = new HttpBridge(PORT, token(this), this);
        bridge.start();
        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, filter);
            }
        } catch (Exception ignored) {
        }
        try {
            IntentFilter usb = new IntentFilter();
            usb.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            usb.addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(usbReceiver, usb, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(usbReceiver, usb);
            }
        } catch (Exception ignored) {
        }
        try {
            if (audio != null) audio.registerAudioDeviceCallback(deviceCallback, main);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundSafe();
        scheduleIdleStop();
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_PAUSE.equals(action)) pause();
        else if (ACTION_RESUME.equals(action)) resume();
        else if (ACTION_STOP.equals(action)) stopPlayback();
        else if (ACTION_NEXT.equals(action)) skip(1);
        else if (ACTION_PREV.equals(action)) skip(-1);
        updateNotification();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (current == this) current = null;
        try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) { }
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
        try { if (audio != null) audio.unregisterAudioDeviceCallback(deviceCallback); } catch (Exception ignored) { }
        stopPlayback();
        cancelIdleStop();
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(1);
        } catch (Exception ignored) {
        }
        if (bridge != null) bridge.stop();
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {
            }
        }
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    // ---------- HTTP routes ----------

    @Override
    public String healthJson() {
        synchronized (lock) {
            return "{\"ok\":true,\"app\":\"margin-tts-bridge\",\"version\":1,\"port\":" + PORT
                    + ",\"playback\":true,\"playing\":" + playing + ",\"paused\":" + paused
                    + ",\"ttsReady\":true,\"mode\":\"" + mode + "\"}";
        }
    }

    @Override
    public String stateJson() {
        synchronized (lock) {
            return "{\"ok\":true,\"playing\":" + playing + ",\"paused\":" + paused
                    + ",\"index\":" + index + ",\"total\":" + sentences.size()
                    + ",\"done\":" + done + ",\"chars\":" + chars
                    + ",\"title\":" + HttpBridge.json(bookTitle)
                    + ",\"chapter\":" + HttpBridge.json(currentChapter())
                    + ",\"current\":" + HttpBridge.json(currentSentence())
                    + lastPosJson()
                    + ",\"keyIndex\":" + keyIndex
                    + ",\"keyCount\":" + azKeys.size()
                    + ",\"keyChars\":" + keyCharsJson()
                    + ",\"googleChars\":" + googleCharsJson()
                    + ",\"engine\":" + HttpBridge.json(mode)
                    + ",\"fallback\":" + fallbackSystem
                    + ",\"usageMonth\":" + HttpBridge.json(monthKey())
                    + ",\"usageChars\":" + usageCharsJson()
                    + ",\"error\":" + HttpBridge.json(error) + "}";
        }
    }

    // Last persisted sentence, independent of the vault permission. The
    // plugin polls this after a stop/restart to put the reader back on it.
    private String lastPosJson() {
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString("posCurrent", "");
            if (cur == null || cur.isEmpty()) return "";
            return ",\"lastTitle\":" + HttpBridge.json(p.getString("posTitle", ""))
                    + ",\"lastCurrent\":" + HttpBridge.json(cur)
                    + ",\"lastIndex\":" + p.getInt("posIndex", 0)
                    + ",\"lastBlock\":" + p.getInt("posBlock", -1)
                    + ",\"lastOffset\":" + p.getInt("posOffset", 0)
                    + ",\"lastAt\":" + p.getLong("posAt", 0);
        } catch (Exception e) {
            return "";
        }
    }

    // Characters synthesized per key in this session, so the plugin can keep
    // independent usage counters for KEY 1 and KEY 2.
    private String keyCharsJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < keyChars.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(keyChars.get(i));
        }
        return sb.append(']').toString();
    }

    // Google characters per voice family in this session: [Chirp3, WaveNet].
    private String googleCharsJson() {
        return "[" + googleChars[0] + "," + googleChars[1] + "]";
    }

    // The app's own monthly counters, so usage is never lost when Obsidian is
    // frozen or the foreground service restarts mid-book.
    private String monthKey() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        return String.format(java.util.Locale.US, "%04d-%02d",
                c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1);
    }

    private void bumpMonthlyUsage(int idx, int n) {
        if (idx < 0 || n <= 0) return;
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String month = monthKey();
            int i = idx >= 3 ? 3 : (idx == 2 ? 2 : (idx == 1 ? 1 : 0));
            int cur;
            if (!month.equals(p.getString("usageMonth", ""))) {
                p.edit().putString("usageMonth", month)
                        .putInt("usage0", 0).putInt("usage1", 0)
                        .putInt("usage2", 0).putInt("usage3", 0).commit();
                cur = 0;
            } else {
                cur = p.getInt("usage" + i, 0);
            }
            p.edit().putInt("usage" + i, cur + n).commit();
        } catch (Exception ignored) {
        }
    }

    // Manual correction from the plugin's settings: replace this month's count
    // for one key, so the bridge stops reporting its old total and the two-key
    // balance starts from the corrected number.
    private void setMonthlyUsage(int idx, int chars) {
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String month = monthKey();
            int i = idx >= 3 ? 3 : (idx == 2 ? 2 : (idx == 1 ? 1 : 0));
            android.content.SharedPreferences.Editor ed = p.edit();
            if (!month.equals(p.getString("usageMonth", ""))) {
                ed.putString("usageMonth", month)
                        .putInt("usage0", 0).putInt("usage1", 0)
                        .putInt("usage2", 0).putInt("usage3", 0);
            }
            ed.putInt("usage" + i, Math.max(0, chars)).commit();
        } catch (Exception ignored) {
        }
    }

    private String usageCharsJson() {
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!monthKey().equals(p.getString("usageMonth", ""))) return "[0,0,0,0]";
            return "[" + p.getInt("usage0", 0) + "," + p.getInt("usage1", 0)
                    + "," + p.getInt("usage2", 0) + "," + p.getInt("usage3", 0) + "]";
        } catch (Exception e) {
            return "[0,0,0,0]";
        }
    }

    // Text of the sentence being spoken right now: the plugin uses it to find
    // its place again after Obsidian was backgrounded or restarted.
    private String currentSentence() {
        synchronized (lock) {
            if (index >= 0 && index < sentences.size()) return sentences.get(index);
        }
        return "";
    }

    @Override
    public String play(String body) throws Exception {
        JSONObject o = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
        JSONArray arr = o.optJSONArray("sentences");
        if (arr == null || arr.length() == 0) throw new Exception("没有可朗读的句子");
        List<String> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) list.add(arr.getString(i));
        JSONObject az = o.optJSONObject("azure");
        final String m = o.optString("mode", "azure");
        final String title = o.optString("title", "");
        final JSONArray marks = o.optJSONArray("marks");
        final String key = az == null ? "" : az.optString("key", "");
        final String key2 = az == null ? "" : az.optString("key2", "");
        final String region = az == null ? "eastasia" : az.optString("region", "eastasia");
        final String region2 = az == null ? "" : az.optString("region2", "");
        // Keys may live in different regions (one per account/resource); keep
        // them aligned with a per-key region list.
        final java.util.LinkedHashMap<String, String> keyMap = new java.util.LinkedHashMap<>();
        if (az != null) {
            JSONArray ka = az.optJSONArray("keys");
            JSONArray ra = az.optJSONArray("regions");
            if (ka != null) {
                for (int i = 0; i < ka.length(); i++) {
                    String k = String.valueOf(ka.optString(i, "")).trim();
                    if (k.isEmpty() || keyMap.containsKey(k)) continue;
                    String rg = (ra != null && i < ra.length()) ? ra.optString(i, "").trim() : "";
                    keyMap.put(k, rg.isEmpty() ? region : rg);
                }
            }
        }
        String v1 = key == null ? "" : key.trim();
        if (!v1.isEmpty() && !keyMap.containsKey(v1)) keyMap.put(v1, region);
        String v2 = key2 == null ? "" : key2.trim();
        if (!v2.isEmpty() && !keyMap.containsKey(v2)) {
            keyMap.put(v2, region2 == null || region2.trim().isEmpty() ? region : region2.trim());
        }
        final List<String> keyList = new ArrayList<>(keyMap.keySet());
        final List<String> regionList = new ArrayList<>(keyMap.values());
        final List<Integer> keySlots = new ArrayList<>();
        for (int i = 0; i < keyList.size(); i++) {
            keySlots.add(keyList.size() == 1 ? (v1.isEmpty() ? 1 : 0) : Math.min(i, 1));
        }
        final int[] limitArr = new int[4];
        JSONArray lim = o.optJSONArray("limitChars");
        if (lim != null) {
            for (int i = 0; i < 4 && i < lim.length(); i++) {
                limitArr[i] = Math.max(0, lim.optInt(i, 0));
            }
        }
        final String voice = az == null ? "zh-CN-XiaoxiaoNeural" : az.optString("voice", "zh-CN-XiaoxiaoNeural");
        final JSONObject g = o.optJSONObject("google");
        final String gKey = g == null ? "" : g.optString("key", "");
        final String gVoice = g == null ? "cmn-CN-Chirp3-HD-Aoede" : g.optString("voice", "cmn-CN-Chirp3-HD-Aoede");
        final float r = (float) o.optDouble("rate", 1.0);
        final int start = o.optInt("start", 0);
        final long stop = o.optLong("stopAt", 0);
        final long autoStop = o.optLong("autoStopAt", 0);
        final double autoHours = o.optDouble("autoStopHours", 0);
        final boolean chapterSoundOn = o.optBoolean("chapterSound", true);
        final String vault = o.optString("vaultPath", "");
        final String bookPathIn = o.optString("bookPath", "");
        final String cover = o.optString("coverTitle", "");
        final String authorIn = o.optString("author", "");
        final JSONArray meta = o.optJSONArray("unitsMeta");
        main.post(() -> {
            if (vault != null && !vault.isEmpty()) {
                vaultPath = vault;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("vaultPath", vault).apply();
            }
            // The book's vault path lets a notification tap land right on it.
            if (bookPathIn != null && !bookPathIn.trim().isEmpty()) {
                bookPath = bookPathIn.trim();
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("bookPath", bookPath).apply();
            }
            doPlay(list, meta, m, title, cover, authorIn, marks, keyList, regionList, keySlots, limitArr, voice, gKey, gVoice, r, start, stop, autoStop, autoHours, chapterSoundOn);
        });
        return "{\"ok\":true,\"total\":" + list.size() + "}";
    }

    private void doPlay(List<String> list, JSONArray meta, String m, String title, String cover, String author,
                        JSONArray marks, List<String> keys, List<String> regions, List<Integer> keySlots,
                        int[] limits, String voice, String gKey, String gVoice, float r, int start, long stop,
                        long autoStop, double autoHours, boolean chapterSoundOn) {
        synchronized (lock) {
            stopInternal();
            mode = m;
            limitChars = limits == null ? new int[] {0, 0, 0, 0} : limits;
            bookTitle = title == null ? "" : title;
            coverTitle = cover == null ? "" : cover.trim();
            bookAuthor = author == null ? "" : author.trim();
            markAt.clear();
            markChapter.clear();
            chapterSound = chapterSoundOn;
            googleKey = gKey == null ? "" : gKey.trim();
            googleVoice = (gVoice == null || gVoice.trim().isEmpty()) ? "cmn-CN-Chirp3-HD-Aoede" : gVoice.trim();
            googleChars[0] = 0;
            googleChars[1] = 0;
            fallbackSystem = false;
            cloudRetryAt = 0;
            cloudRetryStep = 0;
            systemSpeaking = false;
            main.removeCallbacks(cloudRetry);
            if (marks != null) {
                for (int i = 0; i < marks.length(); i++) {
                    JSONObject mark = marks.optJSONObject(i);
                    if (mark == null) continue;
                    markAt.add(mark.optInt("at", 0));
                    markChapter.add(mark.optString("chapter", ""));
                }
            }
            azKeys.clear();
            azKeyRegions.clear();
            azKeySlots.clear();
            keyChars.clear();
            if (keys != null) {
                for (int i = 0; i < keys.size(); i++) {
                    String k = keys.get(i);
                    if (k == null || k.trim().isEmpty()) continue;
                    azKeys.add(k.trim());
                    String rg = (regions != null && i < regions.size()) ? regions.get(i) : "";
                    azKeyRegions.add(rg == null || rg.trim().isEmpty() ? "eastasia" : rg.trim());
                    int slot = (keySlots != null && i < keySlots.size()) ? keySlots.get(i) : Math.min(i, 1);
                    azKeySlots.add(slot);
                    keyChars.add(0);
                }
            }
            azKey = azKeys.isEmpty() ? "" : azKeys.get(0);
            azRegion = azKeyRegions.isEmpty() ? "eastasia" : azKeyRegions.get(0);
            keyIndex = azKeys.isEmpty() ? -1 : 0;
            azVoice = voice;
            rate = (r < 0.1f || r > 5f) ? 1f : r;
            sentences.clear();
            sentences.addAll(list);
            unitBlock.clear();
            unitOffset.clear();
            for (int i = 0; i < list.size(); i++) {
                JSONObject mo = (meta != null && i < meta.length()) ? meta.optJSONObject(i) : null;
                unitBlock.add(mo == null ? -1 : mo.optInt("b", -1));
                unitOffset.add(mo == null ? 0 : mo.optInt("o", 0));
            }
            prepared.clear();
            pending.clear();
            clearCacheFiles();
            index = Math.max(0, Math.min(start, sentences.size() - 1));
            cardChapter = "";
            lastChapter = currentChapter();
            cueUntil = 0;
            main.removeCallbacks(cueTick);
            playing = true;
            paused = false;
            done = false;
            error = "";
            errors = 0;
            chars = 0;
            gen++;
            stopAt = stop > 0 ? stop : 0;
            autoStopAt = autoStop > 0 ? autoStop : 0;
            autoStopHours = (float) (autoHours > 0 ? Math.min(24, autoHours) : 0);
        }
        scheduleSleep();
        if ("system".equals(mode)) {
            ensureTts();
            if (tts != null) {
                try {
                    tts.setSpeechRate(rate);
                } catch (Exception ignored) {
                }
            }
        }
        startCountdownTick();
        requestFocus();
        scanUsbAudio();
        maybePlay();
        updateMetadata();
        if (session != null) session.setSessionActivity(openPendingIntent());
        updateNotification();
        writePosition(true);
        cancelIdleStop();
        main.removeCallbacks(posTick);
        main.postDelayed(posTick, 15000);
    }

    private boolean canWriteVault() {
        if (vaultPath == null || vaultPath.isEmpty()) return false;
        if (Build.VERSION.SDK_INT < 30) return false;
        return Environment.isExternalStorageManager();
    }

    // Persist the current sentence into the vault so the plugin can jump back
    // even after both apps were killed. Written to .obsidian/ to stay out of
    // the file list; atomic temp+rename so a half write is never read.
    private void writePosition(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastPosWrite < 10000) return;
        lastPosWrite = now;
        final String title;
        final String current;
        final int idx;
        final int block;
        final int offset;
        synchronized (lock) {
            title = bookTitle;
            idx = index;
            current = currentSentence();
            block = (idx >= 0 && idx < unitBlock.size()) ? unitBlock.get(idx) : -1;
            offset = (idx >= 0 && idx < unitOffset.size()) ? unitOffset.get(idx) : 0;
        }
        if (title.isEmpty() || current.isEmpty()) return;
        // Remember the last sentence even when the vault is not writable (no
        // "all files" permission): /state hands it back after a restart, so
        // the reader can still resume where playback stopped.
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("posTitle", title)
                    .putString("posCurrent", current)
                    .putInt("posIndex", idx)
                    .putInt("posBlock", block)
                    .putInt("posOffset", offset)
                    .putLong("posAt", now)
                    .commit();
        } catch (Exception ignored) {
        }
        if (!canWriteVault()) return;
        final String json = "{\"title\":" + HttpBridge.json(title)
                + ",\"index\":" + idx
                + ",\"block\":" + block
                + ",\"offset\":" + offset
                + ",\"current\":" + HttpBridge.json(current)
                + ",\"at\":" + now + "}";
        final String base = vaultPath;
        Runnable write = () -> {
            try {
                File dir = new File(base, ".obsidian");
                if (!dir.exists() && !dir.mkdirs()) return;
                File tmp = new File(dir, "margin-tts-pos.tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(json.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                File dst = new File(dir, "margin-tts-pos.json");
                if (!tmp.renameTo(dst)) {
                    try (FileOutputStream out = new FileOutputStream(dst)) {
                        out.write(json.getBytes(StandardCharsets.UTF_8));
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (Exception ignored) {
            }
        };
        if (force) write.run();
        else new Thread(write).start();
    }

    @Override
    public String control(String body) throws Exception {
        JSONObject o = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
        String action = o.optString("action", "");
        if ("pause".equals(action)) main.post(this::pause);
        else if ("resume".equals(action)) main.post(this::resume);
        else if ("stop".equals(action)) main.post(this::stopPlayback);
        else if ("next".equals(action)) main.post(() -> skip(1));
        else if ("prev".equals(action)) main.post(() -> skip(-1));
        else if ("sleep".equals(action)) {
            final long at = o.optLong("at", 0);
            main.post(() -> {
                stopAt = at;
                scheduleSleep();
                startCountdownTick();
                updateMetadata();
                updateNotification();
            });
        }
        else if ("setUsage".equals(action)) {
            setMonthlyUsage(o.optInt("keyIndex", -1), o.optInt("chars", 0));
        }
        else throw new Exception("未知操作：" + action);
        return "{\"ok\":true}";
    }

    private void scheduleIdleStop() {
        main.removeCallbacks(idleStop);
        main.postDelayed(idleStop, IDLE_STOP_MS);
        try {
            if (alarm == null) alarm = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (alarm == null) return;
            Intent i = new Intent(this, IdleReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            idleAlarm = PendingIntent.getBroadcast(this, 21, i, flags);
            long at = System.currentTimeMillis() + IDLE_STOP_MS;
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, idleAlarm);
        } catch (Exception ignored) {
        }
    }

    private void cancelIdleStop() {
        main.removeCallbacks(idleStop);
        try {
            if (alarm != null && idleAlarm != null) alarm.cancel(idleAlarm);
        } catch (Exception ignored) {
        }
        idleAlarm = null;
    }

    private void scheduleSleep() {
        main.removeCallbacks(sleepStop);
        long at = stopAt;
        long auto = autoStopAt;
        if (auto > 0 && (at <= 0 || auto < at)) at = auto;
        if (at <= 0) return;
        long delay = at - System.currentTimeMillis();
        if (delay < 0) delay = 0;
        main.postDelayed(sleepStop, Math.min(delay, Integer.MAX_VALUE));
    }

    private void startCountdownTick() {
        main.removeCallbacks(countdownTick);
        long at = stopAt;
        if (at <= 0) return;
        long left = at - System.currentTimeMillis();
        if (left <= 0) return;
        long delay = left % 60000;
        if (delay < 1000) delay = 60000;
        main.postDelayed(countdownTick, delay);
    }

    // Manual sleep countdown as a bare "hh:mm", shown on the subtitle line.
    private String timerText() {
        long at = stopAt;
        if (at <= 0) return "";
        long left = at - System.currentTimeMillis();
        if (left <= 0) return "";
        long mins = (left + 59999) / 60000;
        long hh = mins / 60;
        long mm = mins % 60;
        return String.format(java.util.Locale.US, "%02d:%02d", hh, mm);
    }

    // ---------- playback ----------

    private void maybePlay() {
        synchronized (lock) {
            if (!playing || done) {
                updateSessionState();
                return;
            }
            if (paused) {
                updateSessionState();
                return;
            }
            if (index >= sentences.size()) {
                finish();
                return;
            }
            refreshChapterCard();
            // Give the chapter cue a moment of silence before the new text:
            // the tone starts, then the sentence follows.
            long cueLeft = cueUntil - System.currentTimeMillis();
            if (cueLeft > 0) {
                main.removeCallbacks(cueTick);
                main.postDelayed(cueTick, cueLeft + 20);
                return;
            }
            if (maybeChapterSound()) {
                // Chime (670ms), then a full second of silence before the new
                // chapter's first sentence. A plain wall-clock wait: playback
                // speed never shortens it, and a stale timestamp from the
                // previous chapter can't make the speech overlap the tone.
                long now = System.currentTimeMillis();
                cueUntil = now + TONE_MS + 80 + CUE_GAP_MS;
                main.removeCallbacks(cueTick);
                main.postDelayed(cueTick, TONE_MS + 100 + CUE_GAP_MS);
                return;
            }
            if ("system".equals(mode)) {
                ensureTts();
                if (ttsReady) speakSystem();
                return;
            }
            if (player != null) return;
            if (fallbackSystem) {
                if (System.currentTimeMillis() < cloudRetryAt) {
                    ensureTts();
                    if (ttsReady) speakSystem();
                    return;
                }
                // Retry the cloud engine from the current sentence.
                fallbackSystem = false;
                cloudRetryAt = 0;
            }
            File f = prepared.get(index);
            if (f == null) {
                requestSynth(index);
                prefetchAhead();
                updateSessionState();
                return;
            }
            // Cloud audio is ready but the OS voice is still reading this
            // sentence. Let it finish; the next sentence starts in the cloud
            // voice, so nothing is spoken twice.
            if (systemSpeaking) {
                File stale = prepared.remove(index);
                if (stale != null) stale.delete();
                return;
            }
            try {
                final MediaPlayer mp = new MediaPlayer();
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                mp.setDataSource(f.getAbsolutePath());
                mp.prepare();
                try {
                    mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(rate).setPitch(1f));
                } catch (Exception ignored) {
                }
                mp.setOnCompletionListener(x -> {
                    synchronized (lock) {
                        if (player == x) {
                            player = null;
                            File done = prepared.remove(index);
                            if (done != null) done.delete();
                            index++;
                        }
                    }
                    prefetchAhead();
                    maybePlay();
                });
                mp.setOnErrorListener((x, what, extra) -> {
                    synchronized (lock) {
                        if (player == x) player = null;
                        errors++;
                        error = "播放失败（" + what + "）";
                        if (index < sentences.size()) index++;
                    }
                    if (errors >= 3) finish();
                    else maybePlay();
                    return true;
                });
                player = mp;
                mp.start();
                errors = 0;
                prefetchAhead();
                updateSessionState();
                updateNotification();
            } catch (Exception e) {
                error = "播放失败：" + String.valueOf(e.getMessage());
                errors++;
                index++;
                if (errors >= 3) finish();
                else maybePlay();
            }
        }
    }

    // ---------- Azure key pool ----------

    private String keyId(String key) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(java.util.Locale.US, "%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(key.hashCode());
        }
    }

    private long keyCoolUntil(String key) {
        try {
            return getSharedPreferences(PREFS, MODE_PRIVATE).getLong("key_" + keyId(key), 0L);
        } catch (Exception e) {
            return 0L;
        }
    }

    private void coolKey(String key, long until) {
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putLong("key_" + keyId(key), until).apply();
        } catch (Exception ignored) {
        }
    }

    // First key that is allowed right now. Normally a rotating cursor keeps
    // two keys 50/50; when their monthly usage differs by more than 5%, the
    // lighter key gets two sentences for every one of the heavier key until
    // they are balanced again. -1 when every key is cooling down.
    private int pickKeyIndex() {
        synchronized (lock) {
            if (azKeys.isEmpty()) return (azKey == null || azKey.isEmpty()) ? -1 : 0;
            long now = System.currentTimeMillis();
            int n = azKeys.size();
            if (n == 2) {
                int[] use = monthlyUsage();
                int hi = Math.max(use[0], use[1]);
                int diff = Math.abs(use[0] - use[1]);
                if (hi > 0 && diff * 100 > hi * 5) {
                    int low = use[0] <= use[1] ? 0 : 1;
                    int high = 1 - low;
                    int step = balanceStep++ % 3;
                    int pick = step == 2 ? high : low;
                    if (!azureKeyReady(pick, now)) pick = 1 - pick;
                    if (azureKeyReady(pick, now)) {
                        keyIndex = pick;
                        keyCursor = (pick + 1) % n;
                        return pick;
                    }
                    // Both unavailable: fall through to the wait logic below.
                }
            }
            int start = ((keyCursor % n) + n) % n;
            long soonest = Long.MAX_VALUE;
            int soonestIdx = start;
            for (int step = 0; step < n; step++) {
                int i = (start + step) % n;
                if (azureKeyLimited(i)) continue;
                long until = keyCoolUntil(azKeys.get(i));
                if (until <= now) {
                    keyIndex = i;
                    keyCursor = (i + 1) % n;
                    return i;
                }
                if (until < soonest) {
                    soonest = until;
                    soonestIdx = i;
                }
            }
            keyIndex = soonestIdx;
            return -1;
        }
    }

    private boolean azureKeyReady(int idx, long now) {
        return idx >= 0 && idx < azKeys.size()
                && !azureKeyLimited(idx)
                && keyCoolUntil(azKeys.get(idx)) <= now;
    }

    private boolean azureKeyLimited(int idx) {
        int slot = (idx >= 0 && idx < azKeySlots.size()) ? azKeySlots.get(idx) : (idx == 1 ? 1 : 0);
        return slotLimited(slot);
    }

    // True when this usage slot has reached its configured stop threshold.
    private boolean slotLimited(int slot) {
        if (slot < 0 || slot > 3) return false;
        int lim = limitChars != null && slot < limitChars.length ? limitChars[slot] : 0;
        if (lim <= 0) return false;
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!monthKey().equals(p.getString("usageMonth", ""))) return false;
            return p.getInt("usage" + slot, 0) >= lim;
        } catch (Exception ignored) {
            return false;
        }
    }

    // This month's characters per Azure key (indices 0/1), from the app's own
    // counters, so the balance decision survives restarts.
    private int[] monthlyUsage() {
        int[] out = {0, 0};
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (monthKey().equals(p.getString("usageMonth", ""))) {
                out[0] = p.getInt("usage0", 0);
                out[1] = p.getInt("usage1", 0);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // Peek: is any key usable right now? Never moves the round-robin cursor.
    private boolean anyKeyReady() {
        synchronized (lock) {
            if (azKeys.isEmpty()) return azKey != null && !azKey.isEmpty()
                    && !slotLimited(0);
            long now = System.currentTimeMillis();
            for (int i = 0; i < azKeys.size(); i++) {
                if (azureKeyReady(i, now)) return true;
            }
            return false;
        }
    }

    private String keyAt(int idx) {
        if (!azKeys.isEmpty() && idx >= 0 && idx < azKeys.size()) return azKeys.get(idx);
        return azKey;
    }

    private String regionAt(int idx) {
        if (!azKeyRegions.isEmpty() && idx >= 0 && idx < azKeyRegions.size()) return azKeyRegions.get(idx);
        return azRegion;
    }

    private long keyWaitMs() {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            long min = Long.MAX_VALUE;
            for (String k : azKeys) min = Math.min(min, keyCoolUntil(k));
            if (min == Long.MAX_VALUE) return 0;
            return Math.max(0, min - now);
        }
    }

    // 429 = throttled (short cooldown, another key takes over), quota/auth
    // failures put the key on a long cooldown so the other one carries on.
    private void markKeyFailure(String key, AzureTts.HttpError e) {
        long now = System.currentTimeMillis();
        String body = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.US);
        boolean quota = body.contains("quota") || body.contains("exhaust") || body.contains("credit")
                || body.contains("out of") || body.contains("limit exceeded");
        long until;
        if (e.code == 401 || e.code == 403) until = now + 12L * 3600 * 1000;
        else if (e.code == 429 && quota) until = now + 3600L * 1000;
        else if (e.code == 429) until = now + Math.max(8000L, e.retryAfterMs);
        else return;
        coolKey(key, until);
    }

    // Usage/billing characters for Azure/Google TTS: a Chinese character (Han
    // ideograph) counts as 2 characters, everything else as 1. The reader's
    // own total-character display is unrelated and still counts one per char.
    private static boolean isHanCodePoint(int cp) {
        return (cp >= 0x3400 && cp <= 0x4DBF)
                || (cp >= 0x4E00 && cp <= 0x9FFF)
                || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0x20000 && cp <= 0x2EBEF)
                || (cp >= 0x2F800 && cp <= 0x2FA1F)
                || (cp >= 0x30000 && cp <= 0x323AF);
    }

    private static int billingChars(String text) {
        if (text == null || text.isEmpty()) return 0;
        int n = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            n += isHanCodePoint(cp) ? 2 : 1;
            i += Character.charCount(cp);
        }
        return n;
    }

    private void requestSynth(final int i) {
        final int myGen;
        final boolean google;
        synchronized (lock) {
            if (fallbackSystem) return;
            if (i < 0 || i >= sentences.size() || prepared.containsKey(i) || pending.contains(i)) return;
            pending.add(i);
            myGen = gen;
            google = "google".equals(mode);
        }
        final String text;
        synchronized (lock) {
            text = sentences.get(i);
        }
        final int billed = billingChars(text);
        synth.submit(() -> {
            try {
                byte[] bytes = null;
                Exception last = null;
                int usedIdx = -1;
                final int attempts = google ? 3 : 6;
                for (int attempt = 0; attempt < attempts; attempt++) {
                    synchronized (lock) {
                        if (myGen != gen) return;
                        if (fallbackSystem) { pending.remove(i); return; }
                    }
                    if (google) {
                        int gi = googleVoice.toLowerCase(java.util.Locale.US).contains("chirp") ? 0 : 1;
                        usedIdx = 2 + gi;
                        if (slotLimited(usedIdx)) {
                            last = new java.io.IOException("Google 本月用量已达到停止阈值");
                            break;
                        }
                        try {
                            bytes = GoogleTts.synthesize(text, googleKey, googleVoice);
                            last = null;
                            break;
                        } catch (Exception e) {
                            last = e;
                            int code = (e instanceof GoogleTts.HttpError)
                                    ? ((GoogleTts.HttpError) e).code : -1;
                            boolean retryable = code == 429 || code == 408 || code == 500
                                    || code == 502 || code == 503 || code == 504 || code < 0;
                            if (!retryable || attempt >= attempts - 1) break;
                            long wait = (e instanceof GoogleTts.HttpError)
                                    ? ((GoogleTts.HttpError) e).retryAfterMs : 0;
                            if (wait <= 0) wait = 1000L * (1L << Math.min(attempt, 3));
                            wait = Math.min(8000, Math.max(600, wait));
                            try {
                                Thread.sleep(wait);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        continue;
                    }
                    int kIdx = pickKeyIndex();
                    if (kIdx < 0) {
                        // Every key is cooling down: hand over to the system
                        // voice now, the retry loop brings the cloud back.
                        last = new java.io.IOException("所有 Azure Key 都暂时不可用（限流/额度用尽）");
                        break;
                    }
                    final String key = keyAt(kIdx);
                    final String region = regionAt(kIdx);
                    usedIdx = kIdx;
                    try {
                        bytes = AzureTts.synthesize(text, key, region, azVoice);
                        last = null;
                        break;
                    } catch (Exception e) {
                        last = e;
                        int code = (e instanceof AzureTts.HttpError) ? ((AzureTts.HttpError) e).code : -1;
                        if (e instanceof AzureTts.HttpError) {
                            markKeyFailure(key, (AzureTts.HttpError) e);
                            // Another key can take over immediately.
                            if (code == 429 || code == 401 || code == 403) {
                                if (anyKeyReady()) continue;
                                break;
                            }
                        }
                        boolean retryable = code == 429 || code == 408 || code == 500
                                || code == 502 || code == 503 || code == 504 || code < 0;
                        if (!retryable || attempt >= attempts - 1) break;
                        long wait = (e instanceof AzureTts.HttpError)
                                ? ((AzureTts.HttpError) e).retryAfterMs : 0;
                        if (wait <= 0) wait = 1000L * (1L << Math.min(attempt, 3));
                        wait = Math.min(8000, Math.max(600, wait));
                        try {
                            Thread.sleep(wait);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                if (last != null) throw last;
                File f = new File(getCacheDir(), "bridge_" + i + ".mp3");
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(bytes);
                }
                synchronized (lock) {
                    prepared.put(i, f);
                    pending.remove(i);
                    chars += billed;
                    if (google) {
                        int gi = googleVoice.toLowerCase(java.util.Locale.US).contains("chirp") ? 0 : 1;
                        googleChars[gi] += billed;
                        usedIdx = 2 + gi;
                    } else if (usedIdx >= 0 && usedIdx < keyChars.size()) {
                        keyChars.set(usedIdx, keyChars.get(usedIdx) + billed);
                    }
                    // A transient failure is over; stop reporting it so the
                    // plugin does not tear the session down on a stale error.
                    if (!fallbackSystem) error = "";
                    cloudRetryStep = 0;
                }
                bumpMonthlyUsage(usedIdx, billed);
                main.post(this::maybePlay);
            } catch (Exception e) {
                final String msg = String.valueOf(e.getMessage());
                synchronized (lock) {
                    pending.remove(i);
                    // Never skip a sentence and never end the session: play
                    // this one with the OS voice and retry the cloud later.
                    fallbackSystem = true;
                    cloudRetryAt = System.currentTimeMillis() + 15000;
                    main.post(this::scheduleCloudRetry);
                    if (index == i) {
                        String detail = msg == null ? "" : msg.replace('\n', ' ').trim();
                        if (detail.length() > 160) detail = detail.substring(0, 160);
                        error = (google ? "Google" : "Azure")
                                + " 暂时不可用（" + detail + "），已改用系统语音，稍后重试";
                    }
                }
                main.post(this::maybePlay);
            }
        });
    }

    private void prefetchAhead() {
        int base;
        synchronized (lock) {
            if (fallbackSystem) return;
            base = index;
        }
        requestSynth(base);
        requestSynth(base + 1);
        requestSynth(base + 2);
    }

    private void speakSystem() {
        synchronized (lock) {
            if (!playing || paused || done || index >= sentences.size() || tts == null) return;
            final int i = index;
            final int myGen = gen;
            final int seq = ++utterSeq;
            setSystemListener(myGen, seq);
            systemSpeaking = true;
            tts.speak(sentences.get(i), TextToSpeech.QUEUE_FLUSH, null, "b" + seq);
            updateSessionState();
        }
    }

    private void setSystemListener(final int myGen, final int seq) {
        if (tts == null) return;
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {
            }

            @Override
            public void onDone(String id) {
                main.post(() -> {
                    synchronized (lock) {
                        systemSpeaking = false;
                        if (myGen != gen || seq != utterSeq || seq == lastUtterDone
                                || paused || !playing || done) return;
                        lastUtterDone = seq;
                        if (index < sentences.size()) index++;
                        if (index >= sentences.size()) {
                            finish();
                            return;
                        }
                    }
                    maybePlay();
                });
            }

            @Override
            public void onError(String id) {
                main.post(() -> {
                    synchronized (lock) {
                        systemSpeaking = false;
                        if (myGen != gen || seq != utterSeq || seq == lastUtterDone) return;
                        lastUtterDone = seq;
                        error = "系统语音合成失败";
                        errors++;
                        if (index < sentences.size()) index++;
                        if (errors >= 3) {
                            finish();
                            return;
                        }
                    }
                    maybePlay();
                });
            }
        });
    }

    private void ensureTts() {
        synchronized (lock) {
            if (tts != null) return;
        }
        tts = new TextToSpeech(this, status -> {
            boolean ok = status == TextToSpeech.SUCCESS;
            synchronized (lock) {
                ttsReady = ok;
                if (ok) {
                    try {
                        tts.setLanguage(java.util.Locale.SIMPLIFIED_CHINESE);
                        tts.setSpeechRate(rate);
                    } catch (Exception ignored) {
                    }
                } else {
                    error = "系统语音引擎初始化失败";
                }
            }
            if (ok) main.post(this::maybePlay);
        });
    }

    // ---------- transport ----------

    void pause() {
        pause(false);
    }

    // fromFocus: paused by an audio focus loss (traffic/call), keep the
    // resume-on-gain flag. A user/noise pause clears it.
    private void pause(boolean fromFocus) {
        synchronized (lock) {
            if (!playing || paused) return;
            paused = true;
            if (!fromFocus) resumeAfterFocus = false;
            if (player != null) {
                try {
                    player.pause();
                } catch (Exception ignored) {
                }
            }
            if (tts != null) {
                try {
                    tts.stop();
                } catch (Exception ignored) {
                }
                systemSpeaking = false;
            }
        }
        updateSessionState();
        updateMetadata();
        updateNotification();
        writePosition(true);
    }

    void resume() {
        boolean started = false;
        requestFocus();
        synchronized (lock) {
            if (!playing || !paused) return;
            paused = false;
            if (player != null) {
                try {
                    player.start();
                    updateSessionState();
                    started = true;
                } catch (Exception ignored) {
                }
            }
        }
        if (!started) {
            main.post(this::maybePlay);
            updateSessionState();
        }
        main.removeCallbacks(posTick);
        main.postDelayed(posTick, 15000);
        updateMetadata();
        updateNotification();
    }

    void stopPlayback() {
        writePosition(true);
        main.removeCallbacks(posTick);
        main.removeCallbacks(cueTick);
        synchronized (lock) {
            cueUntil = 0;
            playing = false;
            paused = false;
            done = false;
            gen++;
            stopInternal();
            index = 0;
            sentences.clear();
            unitBlock.clear();
            unitOffset.clear();
            bookTitle = "";
            coverTitle = "";
            bookAuthor = "";
            markAt.clear();
            markChapter.clear();
            prepared.clear();
            pending.clear();
            clearCacheFiles();
            stopAt = 0;
            autoStopAt = 0;
            autoStopHours = 0;
            fallbackSystem = false;
            cloudRetryAt = 0;
            cloudRetryStep = 0;
            systemSpeaking = false;
        }
        main.removeCallbacks(cloudRetry);
        main.removeCallbacks(sleepStop);
        main.removeCallbacks(countdownTick);
        abandonFocus();
        updateSessionState();
        updateMetadata();
        updateNotification();
        scheduleIdleStop();
    }

    void skip(int delta) {
        synchronized (lock) {
            if (sentences.isEmpty()) return;
            // The plugin sends both a media-session intent and an HTTP
            // fallback for the same tap. They are idempotent for pause/resume
            // but not for skipping, so drop the duplicate within a short
            // window or "next" would jump two sentences.
            long now = System.currentTimeMillis();
            if (delta == lastSkipDir && now - lastSkipAt < 350) return;
            lastSkipAt = now;
            lastSkipDir = delta;
            gen++;
            stopInternal();
            index = Math.max(0, Math.min(sentences.size() - 1, index + delta));
            prunePrepared(index - 1);
            if (paused) {
                updateSessionState();
                // A paused skip changes where the reader must resume; persist
                // it right away so killing both apps cannot lose the move.
                writePosition(true);
                return;
            }
        }
        main.post(this::maybePlay);
        updateSessionState();
    }

    private void prunePrepared(int below) {
        List<Integer> gone = new ArrayList<>();
        for (Integer k : prepared.keySet()) {
            if (k < below) gone.add(k);
        }
        for (Integer k : gone) {
            File f = prepared.remove(k);
            if (f != null) f.delete();
        }
    }

    private void finish() {
        writePosition(true);
        main.removeCallbacks(posTick);
        main.removeCallbacks(cueTick);
        synchronized (lock) {
            cueUntil = 0;
            playing = false;
            paused = false;
            done = true;
            gen++;
            stopInternal();
            stopAt = 0;
            autoStopAt = 0;
            autoStopHours = 0;
            fallbackSystem = false;
            cloudRetryAt = 0;
            cloudRetryStep = 0;
            systemSpeaking = false;
        }
        main.removeCallbacks(cloudRetry);
        main.removeCallbacks(sleepStop);
        main.removeCallbacks(countdownTick);
        abandonFocus();
        updateSessionState();
        updateMetadata();
        updateNotification();
        scheduleIdleStop();
    }

    private void stopInternal() {
        if (player != null) {
            try {
                player.reset();
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
        if (tts != null) {
            try {
                tts.stop();
            } catch (Exception ignored) {
            }
        }
    }

    private void clearCacheFiles() {
        File[] fs = getCacheDir().listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.getName().startsWith("bridge_")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    // ---------- media session & notification ----------

    private void initSession() {
        session = new MediaSession(this, "MarginTtsBridge");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                resume();
            }

            @Override
            public void onPause() {
                pause();
            }

            @Override
            public void onStop() {
                stopPlayback();
            }

            @Override
            public void onSkipToNext() {
                skip(1);
            }

            @Override
            public void onSkipToPrevious() {
                skip(-1);
            }
        });
        android.media.MediaMetadata.Builder md = new android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, "Margin Reader 朗读");
        session.setMetadata(md.build());
        session.setSessionActivity(openPendingIntent());
        session.setActive(true);
    }

    // Tapping the notification card or the system media player brings up the
    // reading screen instead of the bridge's own settings screen. The plugin
    // sends the current book's vault path, which opens that book straight in
    // Margin Reader through its protocol handler; older plugins (no path) or a
    // missing handler only start Obsidian, and without Obsidian the bridge
    // screen stays as the last resort.
    private PendingIntent openPendingIntent() {
        Intent target = obsidianReaderIntent();
        if (target == null) target = obsidianLaunchIntent();
        if (target == null) target = new Intent(this, MainActivity.class);
        return PendingIntent.getActivity(this, 10, target, pendingFlags());
    }

    private Intent obsidianReaderIntent() {
        String path = bookPath;
        if (path == null || path.isEmpty()) {
            try {
                path = getSharedPreferences(PREFS, MODE_PRIVATE).getString("bookPath", "");
            } catch (Exception ignored) {
            }
        }
        if (path == null || path.trim().isEmpty()) return null;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("obsidian://margin-reader-open?file=" + Uri.encode(path.trim())));
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setPackage(OBSIDIAN_PKG);
            if (i.resolveActivity(getPackageManager()) == null) return null;
            return i;
        } catch (Exception ignored) {
            return null;
        }
    }

    private Intent obsidianLaunchIntent() {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(OBSIDIAN_PKG);
            if (i != null) return i;
        } catch (Exception ignored) {
        }
        return null;
    }

    private void updateSessionState() {
        if (session == null) return;
        updateMetadata();
        int state;
        synchronized (lock) {
            if (paused) state = PlaybackState.STATE_PAUSED;
            else if (playing) state = PlaybackState.STATE_PLAYING;
            else state = PlaybackState.STATE_NONE;
        }
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_STOP | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_PLAY_PAUSE)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f);
        session.setPlaybackState(b.build());
        if (state == PlaybackState.STATE_PLAYING) {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(6 * 60 * 60 * 1000L);
        } else {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        }
    }

    // Keep audio focus while paused (so a transient loss can hand it back),
    // but ask for it again whenever playback starts.
    private void requestFocus() {
        if (audio == null) return;
        try {
            synchronized (lock) { if (focusHeld) return; }
            int result;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .setWillPauseWhenDucked(true)
                            .setOnAudioFocusChangeListener(focusListener, main)
                            .build();
                }
                result = audio.requestAudioFocus(focusRequest);
            } else {
                result = audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
            synchronized (lock) {
                focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                if (!focusHeld) resumeAfterFocus = false;
            }
        } catch (Exception ignored) {
        }
    }

    private void abandonFocus() {
        try {
            if (audio != null) {
                if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                    audio.abandonAudioFocusRequest(focusRequest);
                } else {
                    audio.abandonAudioFocus(focusListener);
                }
            }
        } catch (Exception ignored) {
        }
        synchronized (lock) {
            focusHeld = false;
            resumeAfterFocus = false;
        }
    }

    private String currentChapter() {
        String ch = "";
        for (int i = 0; i < markAt.size(); i++) {
            if (markAt.get(i) <= index) ch = markChapter.get(i);
            else break;
        }
        return ch;
    }

    // "书名-作者" for the new media card's second line, using the note's
    // frontmatter values sent by the plugin (falling back to the EPUB title).
    private String bookByline() {
        String b = coverTitle == null ? "" : coverTitle.trim();
        if (b.isEmpty()) b = bookTitle == null ? "" : bookTitle.trim();
        String a = bookAuthor == null ? "" : bookAuthor.trim();
        if (b.isEmpty()) return a;
        return a.isEmpty() ? b : b + "-" + a;
    }

    // A short system notification tone when playback crosses into a new
    // chapter; the first sentence of a fresh session stays silent.
    private boolean maybeChapterSound() {
        if (!chapterSound) return false;
        String ch = currentChapter();
        if (ch == null || ch.isEmpty()) return false;
        if (lastChapter == null || lastChapter.isEmpty()) {
            lastChapter = ch;
            return false;
        }
        if (ch.equals(lastChapter)) return false;
        lastChapter = ch;
        long now = System.currentTimeMillis();
        if (now - chapterSoundAt < 1000) return false;
        chapterSoundAt = now;
        playChapterTone();
        return true;
    }

    // Distinct cue for the per-session safety stop: three falling notes with a
    // hollow (odd-harmonic) timbre, clearly not the ascending two-note chapter
    // chime. Plays on the media stream, so silent mode does not mute it.
    private void playLimitTone() {
        new Thread(() -> {
            AudioTrack track = null;
            try {
                final int sr = 24000;
                final double[] notes = {987.77, 783.99, 587.33};
                final int noteMs = 280;
                final int gapMs = 90;
                int samples = (noteMs * notes.length + gapMs * (notes.length - 1)) * sr / 1000;
                short[] buf = new short[samples];
                int pos = 0;
                for (int n = 0; n < notes.length; n++) {
                    int len = noteMs * sr / 1000;
                    for (int i = 0; i < len; i++) {
                        double t = (double) i / sr;
                        double attack = Math.min(1.0, i / (0.02 * sr));
                        double release = Math.min(1.0, (len - i) / (0.14 * sr));
                        double env = attack * release;
                        double s = Math.sin(2 * Math.PI * notes[n] * t) * 0.30
                                + Math.sin(2 * Math.PI * notes[n] * 3 * t) * 0.06;
                        buf[pos++] = (short) (s * env * Short.MAX_VALUE);
                    }
                    if (n < notes.length - 1) pos += gapMs * sr / 1000;
                }
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sr)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setBufferSizeInBytes(buf.length * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                track.write(buf, 0, buf.length);
                track.play();
                Thread.sleep(1200);
            } catch (Exception ignored) {
            } finally {
                try {
                    if (track != null) {
                        track.stop();
                        track.release();
                    }
                } catch (Exception ignored) {
                }
            }
        }).start();
    }

    private void playChapterTone() {
        // A two-note chime generated in-app on the media stream: longer and
        // more noticeable than a single ToneGenerator beep, and silent mode
        // does not mute it.
        new Thread(() -> {
            AudioTrack track = null;
            try {
                final int sr = 24000;
                final double[] notes = {880.0, 1174.66};
                final int noteMs = 300;
                final int gapMs = 70;
                int samples = (noteMs * notes.length + gapMs * (notes.length - 1)) * sr / 1000;
                short[] buf = new short[samples];
                int pos = 0;
                for (int n = 0; n < notes.length; n++) {
                    int len = noteMs * sr / 1000;
                    for (int i = 0; i < len; i++) {
                        double t = (double) i / sr;
                        double attack = Math.min(1.0, i / (0.015 * sr));
                        double release = Math.min(1.0, (len - i) / (0.10 * sr));
                        double env = attack * release;
                        double s = Math.sin(2 * Math.PI * notes[n] * t) * 0.28
                                + Math.sin(2 * Math.PI * notes[n] * 2 * t) * 0.05;
                        buf[pos++] = (short) (s * env * Short.MAX_VALUE);
                    }
                    if (n < notes.length - 1) pos += gapMs * sr / 1000;
                }
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sr)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setBufferSizeInBytes(buf.length * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                track.write(buf, 0, buf.length);
                track.play();
                Thread.sleep(900);
            } catch (Exception ignored) {
            } finally {
                try {
                    if (track != null) {
                        track.stop();
                        track.release();
                    }
                } catch (Exception ignored) {
                }
            }
        }).start();
    }

    // A generated "cover" carrying the book title: SystemUI switches the
    // media card to the artwork layout (cover left, text middle, controls
    // right) only when the session has art. With no active book we show the
    // app's own launcher icon instead of a text cover.
    private Bitmap coverFor(String title) {
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) {
            Bitmap icon = launcherArt();
            if (icon != null) return icon;
            t = "朗读桥";
        }
        synchronized (lock) {
            if (artBitmap != null && t.equals(artTitle)) return artBitmap;
        }
        Bitmap bmp = renderCover(t);
        synchronized (lock) {
            artTitle = t;
            artBitmap = bmp;
        }
        return bmp;
    }

    // Wide art for Android 16+'s media card, where the artwork fills the card
    // background. 16:9 fits the narrower two-card widget closely; the full
    // width single-card variant crops only a little vertically, keeping the
    // title inside the safe margins in both layouts.
    private Bitmap wideCoverFor(String title) {
        String t = title == null ? "" : title.trim();
        synchronized (lock) {
            if (t.isEmpty()) {
                if (wideIdleArt != null) return wideIdleArt;
            } else if (wideArtBitmap != null && t.equals(wideArtTitle)) {
                return wideArtBitmap;
            }
        }
        Bitmap bmp = t.isEmpty() ? renderIdleWideCover() : renderCoverWide(t);
        synchronized (lock) {
            if (t.isEmpty()) wideIdleArt = bmp;
            else {
                wideArtTitle = t;
                wideArtBitmap = bmp;
            }
        }
        return bmp;
    }

    // Idle / no-book artwork for the wide media card: a pre-rendered 16:9
    // resource built from the new launcher icon (soft purple ambient
    // background + complete icon centred in the safe area).
    private Bitmap renderIdleWideCover() {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inScaled = false;
            Bitmap res = BitmapFactory.decodeResource(getResources(), R.drawable.ic_idle_wide, opts);
            if (res != null) return res;
        } catch (Exception ignored) {
        }
        final int w = 960;
        final int h = 540;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setShader(new android.graphics.LinearGradient(
                0, 0, w, h,
                new int[] {Color.rgb(39, 28, 60), Color.rgb(26, 18, 45)},
                null, android.graphics.Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, bg);
        try {
            android.graphics.drawable.Drawable d = getDrawable(R.mipmap.ic_launcher);
            if (d != null) {
                int box = 300;
                int left = (w - box) / 2;
                int top = (h - box) / 2;
                d.setBounds(left, top, left + box, top + box);
                d.draw(canvas);
            }
        } catch (Exception ignored) {
        }
        return bmp;
    }

    // Android 16 (API 36) changed the system media player card to the
    // full-art background layout (with a horizontal card carousel when several
    // apps are playing). Older releases keep the compact notification layout.
    private static boolean newMediaUi() {
        return Build.VERSION.SDK_INT >= 36;
    }

    // The launcher icon as a bitmap (adaptive icons draw fine into a canvas).
    private Bitmap launcherArt() {
        synchronized (lock) {
            if (appIconLoaded) return appIconArt;
        }
        Bitmap bmp = null;
        try {
            android.graphics.drawable.Drawable d = getDrawable(R.mipmap.ic_launcher);
            if (d != null) {
                bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                d.setBounds(0, 0, 512, 512);
                d.draw(c);
            }
        } catch (Exception ignored) {
        }
        synchronized (lock) {
            appIconArt = bmp;
            appIconLoaded = true;
        }
        return bmp;
    }

    private Bitmap renderCover(String rawTitle) {
        return renderCoverSized(rawTitle, 512, 512, 56, 56, 240f);
    }

    // High-res wide artwork for Android 16+'s media card. SystemUI enlarges
    // the artwork by about 1.5x and centre-crops it, so the title is kept in
    // the central region that stays visible after that crop (and remains
    // crisp instead of being stretched up from a small bitmap).
    private Bitmap renderCoverWide(String rawTitle) {
        return renderCoverSized(rawTitle, 1920, 1080, 400, 310, 150f);
    }

    private Bitmap renderCoverSized(String rawTitle, int w, int h, int marginX, int marginY, float fontCap) {
        final int maxW = w - marginX * 2;
        final int maxH = h - marginY * 2;
        String t = rawTitle == null ? "" : rawTitle.trim();
        // Book-title marks are noise on a cover.
        if (t.startsWith("《") && t.endsWith("》") && t.length() > 2) {
            t = t.substring(1, t.length() - 1).trim();
        }
        if (t.isEmpty()) t = "朗读桥";
        int n = t.codePointCount(0, t.length());
        int maxLines = Math.max(1, Math.min(6, n));
        // Pick the line count whose ideal glyph size is the largest, so the
        // text fills the available area as much as the cap allows.
        float best = 0f;
        int bestLines = 1;
        for (int lines = 1; lines <= maxLines; lines++) {
            int per = (int) Math.ceil(n / (double) lines);
            float byWidth = (float) maxW / Math.max(1, per);
            float byHeight = (float) maxH / (lines * 1.18f);
            float candidate = Math.min(byWidth, byHeight);
            if (candidate > best) {
                best = candidate;
                bestLines = lines;
            }
        }
        best = Math.min(best, fontCap);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.rgb(246, 241, 230));
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        text.setTextAlign(Paint.Align.CENTER);
        List<String> lines = new ArrayList<>();
        int base = n / bestLines;
        int rem = n % bestLines;
        int cp = 0;
        for (int i = 0; i < bestLines; i++) {
            int len = base + (i < rem ? 1 : 0);
            if (len <= 0) continue;
            int s0 = t.offsetByCodePoints(0, cp);
            int s1 = t.offsetByCodePoints(0, cp + len);
            String line = t.substring(s0, s1).trim();
            if (!line.isEmpty()) lines.add(line);
            cp += len;
        }
        if (lines.isEmpty()) lines.add(t);
        text.setTextSize(best);
        float widest = 0f;
        for (String line : lines) widest = Math.max(widest, text.measureText(line));
        if (widest > maxW && widest > 0) {
            best *= (float) maxW / widest;
            text.setTextSize(best);
        }
        Paint.FontMetrics fm = text.getFontMetrics();
        float lineH = (fm.descent - fm.ascent) * 1.12f;
        float totalH = lineH * lines.size();
        if (totalH > maxH) {
            best *= (float) maxH / totalH;
            text.setTextSize(best);
            fm = text.getFontMetrics();
            lineH = (fm.descent - fm.ascent) * 1.12f;
            totalH = lineH * lines.size();
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Color.rgb(38, 54, 66));
        float y = h / 2f - totalH / 2f - fm.ascent;
        for (String line : lines) {
            canvas.drawText(line, w / 2f, y, text);
            y += lineH;
        }
        return bmp;
    }

    private void updateMetadata() {
        if (session == null) return;
        String ch;
        String album;
        String byline;
        boolean isPlaying;
        boolean isPaused;
        synchronized (lock) {
            ch = currentChapter();
            album = bookTitle;
            byline = bookByline();
            isPlaying = playing;
            isPaused = paused;
        }
        String status = isPaused ? "已暂停" : (isPlaying ? "播放中" : "待命");
        String timer = timerText();
        boolean newUi = newMediaUi();
        String title = ch.isEmpty() ? (album.isEmpty() ? "Margin Reader 朗读" : album) : ch;
        // While the manual sleep timer runs, the second line is just the
        // countdown (no state text, no brackets). On Android 16+'s media card
        // the second line shows the book-author byline instead of the
        // transport state; older releases keep the status line.
        String second = timer.isEmpty()
                ? ((newUi && (isPlaying || isPaused) && !byline.isEmpty()) ? byline : status)
                : timer;
        String coverName = (isPlaying || isPaused)
                ? (coverTitle.isEmpty() ? album : coverTitle)
                : "";
        Bitmap square = coverFor(coverName);
        Bitmap art = newUi ? wideCoverFor(coverName) : square;
        try {
            android.media.MediaMetadata.Builder md = new android.media.MediaMetadata.Builder()
                    .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, second)
                    .putString(android.media.MediaMetadata.METADATA_KEY_ALBUM, album);
            if (art != null) {
                md.putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, art);
                md.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, art);
            }
            session.setMetadata(md.build());
        } catch (Exception ignored) {
        }
    }

    private void createChannel() {        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "朗读桥", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("原生朗读服务");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private void startForegroundSafe() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(1, n);
        }
    }

    private void updateNotification() {
        if (destroyed) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(1, buildNotification());
    }

    // Chapter changes should retitle the card even when the chapter cue is off.
    private void refreshChapterCard() {
        String ch;
        synchronized (lock) {
            ch = currentChapter();
            if (ch.equals(cardChapter)) return;
            cardChapter = ch;
        }
        updateMetadata();
        updateNotification();
    }

    private Notification buildNotification() {
        boolean isPlaying;
        boolean isPaused;
        String title;
        String text;
        String book;
        String coverName;
        synchronized (lock) {
            isPlaying = playing;
            isPaused = paused;
            book = bookTitle;
            String ch = currentChapter();
            // The cover carries the book title; the text lines show the
            // chapter and the transport state (or the book-author byline on
            // the new Android 16+ media card).
            title = !ch.isEmpty() ? ch : (book.isEmpty() ? "朗读桥" : book);
            String timer = timerText();
            String status = isPaused ? "已暂停" : (isPlaying ? "播放中" : "待命");
            String byline = bookByline();
            text = timer.isEmpty()
                    ? ((newMediaUi() && (isPlaying || isPaused) && !byline.isEmpty()) ? byline : status)
                    : timer;
            coverName = (isPlaying || isPaused)
                    ? (coverTitle.isEmpty() ? book : coverTitle)
                    : "";
        }
        PendingIntent open = openPendingIntent();
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_reader)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(isPlaying && !isPaused)
                .setLargeIcon(coverFor(coverName))
                .addAction(new Notification.Action.Builder(R.drawable.ic_skip_prev,
                        "上一句", action(ACTION_PREV, 11)).build())
                .addAction(new Notification.Action.Builder(
                        isPaused ? R.drawable.ic_play : R.drawable.ic_pause,
                        isPaused ? "继续" : "暂停",
                        action(isPaused ? ACTION_RESUME : ACTION_PAUSE, 12)).build())
                .addAction(new Notification.Action.Builder(R.drawable.ic_skip_next,
                        "下一句", action(ACTION_NEXT, 13)).build())
                .addAction(new Notification.Action.Builder(R.drawable.ic_stop,
                        "停止", action(ACTION_STOP, 14)).build());
        if (session != null) {
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }
        return b.build();
    }

    private PendingIntent action(String a, int code) {
        Intent i = new Intent(this, BridgeService.class).setAction(a);
        return PendingIntent.getService(this, code, i, pendingFlags());
    }

    private static int pendingFlags() {
        return Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
    }
}
