package tw.eddiehsu.meetingnotes;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

/**
 * 錄音與背景轉錄共用的前景服務。
 *
 * 錄音中（麥克風類型）：Android 會讓進入背景的 App 只收到靜音；錄音時啟動這個服務，
 * 系統就把 App 視為「前景使用麥克風」，螢幕關閉或切到其他 App 時仍能收音。
 * v2.6.0 起由 NativeRecorder 在這個服務裡直接錄音；舊的網頁錄音模式仍可只開服務。
 *
 * 轉錄中（資料同步類型）：沒有前景服務時，App 進入背景幾秒後就會被系統凍結、斷網。
 * 網頁端的轉錄佇列還有工作時用 setWork() 告知，服務就留著，讓轉錄跑完。
 * Android 12 起不能從背景啟動前景服務，所以錄音結束時不先停服務再重開，而是同一個服務直接換類型。
 *
 * 靜態方法可從任何執行緒呼叫；服務的狀態一律在主執行緒更新。
 */
public class RecordingService extends Service {
    private static final String TAG = "RecordingService";
    static final String CHANNEL_ID = "recording";
    static final String WORK_CHANNEL_ID = "transcribing";
    static final int NOTIFICATION_ID = 1001;
    static final int WORK_NOTIFICATION_ID = 1002;
    private static final String DEFAULT_REC_TEXT = "錄音中，螢幕關閉也會持續收音";
    private static final String DEFAULT_WORK_TEXT = "正在整理錄音";
    // 工作剛結束時多留幾秒：下一件工作（最後一段轉錄、自動產生會議記錄）由網頁端接著回報，中間不能斷
    private static final long GRACE_MS = 8000;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable refreshTask = RecordingService::refresh;
    private static volatile RecordingService self;
    private static volatile boolean recording, working;
    private static volatile boolean pageGone; // App 已從最近使用清單滑掉，不會再有轉錄工作
    private static volatile long graceUntil;
    private static volatile String recText = DEFAULT_REC_TEXT, workText = DEFAULT_WORK_TEXT;

    private PowerManager.WakeLock wakeLock;
    private int lastStartId;
    private boolean finished;

    /** 開始錄音（App 必須在畫面上）。 */
    static void startRecording(Context ctx, String text) {
        recText = text == null || text.isEmpty() ? DEFAULT_REC_TEXT : text;
        pageGone = false;
        recording = true;
        try {
            ContextCompat.startForegroundService(ctx, new Intent(ctx, RecordingService.class));
        } catch (RuntimeException e) {
            recording = false;
            throw e;
        }
    }

    /** 錄音結束：還有轉錄工作就換成轉錄通知，沒有就收掉服務。 */
    static void endRecording() {
        recording = false;
        if (!pageGone) graceUntil = SystemClock.elapsedRealtime() + GRACE_MS;
        main.post(refreshTask);
    }

    /** 網頁端回報有沒有轉錄工作在進行。 */
    static void setWork(Context ctx, boolean on, String text) {
        final Context app = ctx.getApplicationContext();
        main.post(() -> {
            if (on) {
                pageGone = false;
                working = true;
                workText = text == null || text.isEmpty() ? DEFAULT_WORK_TEXT : text;
                if (self == null) {
                    try {
                        ContextCompat.startForegroundService(app, new Intent(app, RecordingService.class));
                    } catch (Exception e) { // 已經在背景時 Android 不允許啟動，等使用者回到 App 再繼續
                        working = false;
                        Log.w(TAG, "background work not allowed", e);
                    }
                    return;
                }
            } else {
                if (!working) return;
                working = false;
                if (!pageGone) graceUntil = SystemClock.elapsedRealtime() + GRACE_MS;
            }
            if (!recording) refresh(); // 錄音中只記下狀態，錄音結束時再換成轉錄通知
        });
    }

    /** 服務是否正在讓 App 於背景運作。 */
    static boolean isActive() {
        return self != null;
    }

    private static void refresh() {
        RecordingService s = self;
        if (s != null) s.update();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        self = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        self = this;
        finished = false;
        // startForegroundService 之後一定要呼叫 startForeground，就算工作已經結束也一樣
        show();
        if (!recording && !working) update();
        return START_NOT_STICKY;
    }

    private void update() {
        main.removeCallbacks(refreshTask);
        long grace = graceUntil - SystemClock.elapsedRealtime();
        if (recording || working || grace > 0) {
            show();
            if (!recording && !working) main.postDelayed(refreshTask, grace + 50);
            return;
        }
        // 若同時又有新的啟動要求，stopSelfResult 會回傳 false，由接下來的 onStartCommand 接手
        if (stopSelfResult(lastStartId)) {
            finished = true;
            if (self == this) self = null;
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        }
    }

    private void show() {
        final boolean rec = recording;
        createChannels();

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new NotificationCompat.Builder(this, rec ? CHANNEL_ID : WORK_CHANNEL_ID)
                .setSmallIcon(rec ? R.drawable.ic_stat_mic : R.drawable.ic_stat_text)
                .setContentTitle("會議速記")
                .setContentText(rec ? recText : working ? workText : DEFAULT_WORK_TEXT)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build();

        int type = 0;
        if (rec) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        }
        try {
            ServiceCompat.startForeground(this, rec ? NOTIFICATION_ID : WORK_NOTIFICATION_ID, n, type);
        } catch (RuntimeException e) {
            if (rec) throw e;
            Log.w(TAG, "startForeground", e);
        }

        // 讓 CPU 在螢幕關閉時繼續運作，切段計時與轉錄才不會停
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meetingnotes:recording");
                wakeLock.setReferenceCounted(false);
            }
        }
        if (wakeLock != null) wakeLock.acquire(6 * 60 * 60 * 1000L); // 最長 6 小時，避免異常時一直不放
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "錄音中", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("錄音時常駐的通知，讓螢幕關閉時也能持續收音");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(WORK_CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(WORK_CHANNEL_ID, "背景轉錄", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("轉錄與整理會議記錄時常駐的通知，讓切到其他 App 或螢幕關閉時也能繼續");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    /** Android 15 起，資料同步類型在背景一天最多 6 小時，時間到必須馬上停止，否則 App 會被強制關閉。 */
    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "foreground time limit reached");
        working = false;
        graceUntil = 0;
        update();
    }

    @Override
    public void onDestroy() {
        if (self == this) self = null;
        final NativeRecorder r = NativeRecorder.current;
        // 服務被系統結束時錄音也要收尾，不能讓麥克風一直開著（自己正常結束時沒有錄音，不必處理）
        if (r != null && !finished) new Thread(r::stop, "stop-recording").start();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 使用者從最近使用的 App 中滑掉 App：畫面不在了，轉錄留到下次開啟再繼續；
        // 錄音當成按下「結束」，好好收尾存檔後（NativeRecorder 會呼叫 endRecording）再停服務
        pageGone = true;
        working = false;
        graceUntil = 0;
        final NativeRecorder r = NativeRecorder.current;
        if (r != null) new Thread(r::stop, "stop-recording").start();
        else {
            recording = false;
            update();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
