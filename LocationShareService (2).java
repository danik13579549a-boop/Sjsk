package com.distancetouch.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationAvailability;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.google.firebase.Timestamp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.ListenerRegistration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Foreground service (тип location). Запускается ТОЛЬКО пользователем (кнопка в приложении + диалог согласия)
 * и работает, пока горит постоянное уведомление с кнопкой «Остановить».
 *
 * Что делает:
 *  1) получает собственные координаты (Fused Location);
 *  2) если пользователь выбрал друзей («Делиться с этим другом») — публикует ТЕКУЩУЮ точку в locations/{uid}
 *     (только им в viewers; истории нет; при остановке документ удаляется);
 *  3) слушает locations/{friendUid} друзей, которые поделились с вами;
 *  4) считает расстояние (Haversine), применяет гистерезис/cooldown и запускает вибрацию/звук.
 */
public class LocationShareService extends Service {
    public static final String ACTION_START = "com.distancetouch.app.action.START";
    public static final String ACTION_STOP = "com.distancetouch.app.action.STOP";

    private static final int NOTIF_ID = 1001;
    private static final int ALERT_NOTIF_BASE = 2000;

    private static final long LOCATION_INTERVAL_MS = 5_000;
    private static final long UPLOAD_MIN_INTERVAL_MS = 8_000;    // экономия квоты записей Firestore
    private static final long FRIEND_STALE_MS = 45_000;          // нет свежих данных от друга дольше — не используем
    private static final long OWN_FIX_MAX_AGE_MS = 30_000;
    private static final long SERVER_TS_MAX_AGE_MS = 120_000;    // грубая проверка первого снимка (допуск на расхождение часов)
    private static final long CLIENT_SERVER_MAX_DELTA_MS = 60_000; // защита от «залежавшихся» отложенных записей
    private static final float MAX_ACCURACY_M = 150f;            // точность хуже — расстояние не считаем
    private static final long ALERT_COOLDOWN_MS = 30_000;
    private static final long TICK_MS = 5_000;

    private static final class Fix {
        final double lat, lon; final float acc; final long elapsedAt;
        Fix(double lat, double lon, float acc, long elapsedAt) { this.lat = lat; this.lon = lon; this.acc = acc; this.elapsedAt = elapsedAt; }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private FusedLocationProviderClient fused;
    private LocationCallback locationCallback;
    private ListenerRegistration friendsReg;

    private String me;
    private boolean started = false;
    private boolean stopping = false;

    private final Map<String, Friend> friends = new HashMap<>();
    private final Map<String, ListenerRegistration> friendLocRegs = new HashMap<>();
    private final Map<String, Fix> friendFix = new HashMap<>();
    private final Map<String, ProximityEngine> engines = new HashMap<>();

    private Fix myFix;
    private long lastUploadElapsed = 0;
    private List<String> lastViewers = new ArrayList<>();
    private boolean docExists = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!started) return;
            evaluateAll();
            main.postDelayed(this, TICK_MS);
        }
    };

    @Nullable @Override public IBinder onBind(Intent intent) { return null; }

    /** Пользователь включил передачу и ещё не выключил её в приложении. */
    static boolean isEnabled(android.content.Context c) {
        return c.getSharedPreferences("share", MODE_PRIVATE).getBoolean("on", false);
    }

    static void setEnabled(android.content.Context c, boolean on) {
        c.getSharedPreferences("share", MODE_PRIVATE).edit().putBoolean("on", on).apply();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            // Нужен вызов startForeground, если сервис запущен через startForegroundService — но при STOP мы уже в foreground.
            setEnabled(this, false);
            stopAll();
            return START_NOT_STICKY;
        }
        // Перезапуск системой (intent == null) — только если пользователь не выключал передачу.
        if (intent == null && !isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null || !hasFineLocation()) {
            // startForegroundService обязывает вызвать startForeground — делаем это, затем останавливаемся.
            promoteToForeground(buildNotification("Не удалось запустить: нет входа или разрешения"));
            stopAll();
            return START_NOT_STICKY;
        }

        promoteToForeground(buildNotification("Запуск…"));
        if (!started) {
            started = true;
            me = user.getUid();
            setEnabled(this, true);
            begin();
        }
        // START_STICKY: если система выгрузит сервис, она запустит его снова. Уведомление при этом всегда видно.
        return START_STICKY;
    }

    // ------------------------------------------------------------------ запуск / остановка

    private void begin() {
        StatusBus.setServiceRunning(true);

        friendsReg = FirestoreRepo.listenFriends(me, list -> {
            friends.clear();
            for (Friend f : list) friends.put(f.uid, f);
            syncFriendListeners();
            publishIfNeeded(true);
            evaluateAll();
            updateNotification();
        });

        fused = LocationServices.getFusedLocationProviderClient(this);
        locationCallback = new LocationCallback() {
            @Override public void onLocationResult(LocationResult r) {
                Location l = r.getLastLocation();
                if (l == null) return;
                onOwnLocation(l);
            }
            @Override public void onLocationAvailability(LocationAvailability a) {
                StatusBus.setGpsAvailable(a.isLocationAvailable());
            }
        };
        requestLocationUpdates();
        main.postDelayed(tick, TICK_MS);
        main.post(heartbeat);
    }

    @SuppressLint("MissingPermission")
    private void requestLocationUpdates() {
        if (!hasFineLocation()) { stopAll(); return; }
        LocationRequest req = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS)
                .setMinUpdateIntervalMillis(LOCATION_INTERVAL_MS / 2)
                .build();
        fused.requestLocationUpdates(req, locationCallback, Looper.getMainLooper())
                .addOnFailureListener(e -> stopAll());
    }

    /** Если GPS молчит (телефон лежит неподвижно / экран выключен) — сами запрашиваем свежую точку. */
    private final Runnable heartbeat = new Runnable() {
        @SuppressLint("MissingPermission")
        @Override public void run() {
            if (!started) return;
            if (hasFineLocation() && (myFix == null || SystemClock.elapsedRealtime() - myFix.elapsedAt > 12_000)) {
                fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                        .addOnSuccessListener(l -> { if (started && l != null) onOwnLocation(l); });
            }
            main.postDelayed(this, 12_000);
        }
    };

    private void stopAll() {
        if (stopping) return;
        stopping = true;
        started = false;
        main.removeCallbacksAndMessages(null);
        if (fused != null && locationCallback != null) fused.removeLocationUpdates(locationCallback);
        if (friendsReg != null) friendsReg.remove();
        for (ListenerRegistration r : friendLocRegs.values()) r.remove();
        friendLocRegs.clear();
        // Приватность: при остановке немедленно удаляем свою точку с сервера.
        if (me != null && FirebaseAuth.getInstance().getCurrentUser() != null) {
            FirestoreRepo.deleteMyLocation(me);
        }
        StatusBus.setServiceRunning(false);
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (!stopping) stopAll();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ собственные координаты

    private void onOwnLocation(Location l) {
        if (!Geo.isValidCoordinate(l.getLatitude(), l.getLongitude())) return;
        // Не заменяем свежую точную точку намного более грубой (скачки сети в помещении).
        float acc = l.hasAccuracy() ? l.getAccuracy() : 9999f;
        if (myFix != null && SystemClock.elapsedRealtime() - myFix.elapsedAt < 15_000
                && acc > 100f && acc > myFix.acc * 2) return;
        myFix = new Fix(l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : 9999f,
                SystemClock.elapsedRealtime());
        publishIfNeeded(false);
        evaluateAll();
    }

    /** Публикация точки — только пока есть друзья, которым пользователь явно разрешил её видеть. */
    private void publishIfNeeded(boolean viewersChanged) {
        List<String> viewers = new ArrayList<>();
        for (Friend f : friends.values()) if (f.shareLocation) viewers.add(f.uid);

        if (viewers.isEmpty()) {
            if (docExists) {                       // перестали делиться со всеми → сразу удаляем точку
                FirestoreRepo.deleteMyLocation(me);
                docExists = false;
            }
            lastViewers = viewers;
            StatusBus.setUploading(false);
            return;
        }
        if (myFix == null) return;
        long now = SystemClock.elapsedRealtime();
        boolean changed = viewersChanged && !new HashSet<>(viewers).equals(new HashSet<>(lastViewers));
        if (!changed && now - lastUploadElapsed < UPLOAD_MIN_INTERVAL_MS) return;
        if (myFix.acc > 300f) return;              // не публикуем совсем грубые координаты

        FirestoreRepo.writeMyLocation(me, myFix.lat, myFix.lon, myFix.acc, viewers);
        lastUploadElapsed = now;
        lastViewers = viewers;
        docExists = true;
        StatusBus.setUploading(true);
    }

    // ------------------------------------------------------------------ координаты друзей

    private void syncFriendListeners() {
        // отписываемся от бывших друзей
        for (String uid : new ArrayList<>(friendLocRegs.keySet())) {
            if (!friends.containsKey(uid)) {
                friendLocRegs.remove(uid).remove();
                friendFix.remove(uid);
                engines.remove(uid);
                StatusBus.remove(uid);
            }
        }
        // подписываемся на новых
        for (String uid : friends.keySet()) {
            if (friendLocRegs.containsKey(uid)) continue;
            final String friendUid = uid;
            ListenerRegistration reg = FirestoreRepo.locationDoc(friendUid).addSnapshotListener((snap, err) -> {
                if (!started) return;
                if (err != null) {                 // правила не пускают: друг мне не открывал доступ
                    friendFix.remove(friendUid);
                    // После ошибки Firestore навсегда закрывает слушатель. Снимаем его и пробуем
                    // подписаться заново через 10 с — иначе, когда друг включит «делиться», мы этого не увидим.
                    ListenerRegistration dead = friendLocRegs.remove(friendUid);
                    if (dead != null) dead.remove();
                    evaluateAll();
                    main.postDelayed(() -> {
                        if (started && friends.containsKey(friendUid)) syncFriendListeners();
                    }, 10_000);
                    return;
                }
                if (snap == null || !snap.exists()) {
                    friendFix.remove(friendUid);
                    evaluateAll();
                    return;
                }
                if (snap.getMetadata().isFromCache()) return;   // кэш = потенциально устаревшие данные

                Double lat = snap.getDouble("lat");
                Double lon = snap.getDouble("lon");
                Double acc = snap.getDouble("accuracy");
                Timestamp upd = snap.getTimestamp("updatedAt");
                Long clientTime = snap.getLong("clientTime");
                if (lat == null || lon == null || acc == null || upd == null || clientTime == null) return;
                if (!Geo.isValidCoordinate(lat, lon)) return;

                long serverMs = upd.toDate().getTime();
                // 1) запись «залежалась» в очереди отправителя → время сервера не соответствует моменту измерения
                if (Math.abs(serverMs - clientTime) > CLIENT_SERVER_MAX_DELTA_MS) return;
                // 2) первый снимок после подключения: документ не должен быть древним
                if (System.currentTimeMillis() - serverMs > SERVER_TS_MAX_AGE_MS) return;

                friendFix.put(friendUid, new Fix(lat, lon, acc.floatValue(), SystemClock.elapsedRealtime()));
                evaluateAll();
            });
            friendLocRegs.put(uid, reg);
        }
    }

    // ------------------------------------------------------------------ расстояние и триггеры

    private void evaluateAll() {
        if (!started) return;
        long now = SystemClock.elapsedRealtime();
        AppSettings s = AppSettings.load(this);
        boolean alertsEnabled = s.vibrationEnabled || s.soundEnabled;

        boolean ownOk = myFix != null && now - myFix.elapsedAt <= OWN_FIX_MAX_AGE_MS && myFix.acc <= MAX_ACCURACY_M;

        for (Friend f : friends.values()) {
            ProximityEngine eng = engines.get(f.uid);
            if (eng == null) { eng = new ProximityEngine(ALERT_COOLDOWN_MS); engines.put(f.uid, eng); }

            Fix ff = friendFix.get(f.uid);
            FriendStatus status;
            if (ff == null) {
                eng.reset();
                status = FriendStatus.of(FriendStatus.State.NO_DATA);
            } else if (now - ff.elapsedAt > FRIEND_STALE_MS) {
                eng.reset();
                status = FriendStatus.of(FriendStatus.State.STALE);
            } else if (myFix == null || now - myFix.elapsedAt > OWN_FIX_MAX_AGE_MS) {
                status = FriendStatus.of(FriendStatus.State.WAITING_OWN_GPS);
            } else if (!ownOk || ff.acc > MAX_ACCURACY_M) {
                status = FriendStatus.of(FriendStatus.State.LOW_ACCURACY);
            } else {
                double d = Geo.haversineMeters(myFix.lat, myFix.lon, ff.lat, ff.lon);
                ProximityEngine.Event ev = eng.update(d, s.distanceM, now);
                if (ev == ProximityEngine.Event.ENTERED_ALERT && alertsEnabled) {
                    fireAlert(f, (int) Math.round(d), s);
                }
                status = new FriendStatus(FriendStatus.State.OK, (int) Math.round(d),
                        (int) Math.ceil(Math.max(myFix.acc, ff.acc)), eng.isInside());
            }
            StatusBus.put(f.uid, status);
        }
    }

    private void fireAlert(Friend f, int distanceM, AppSettings s) {
        if (s.vibrationEnabled) AlertPlayer.vibrate(this, s.power);
        if (s.soundEnabled) AlertPlayer.playSound(this, s.volume, s.tone);

        Notification n = new NotificationCompat.Builder(this, DistanceTouchApp.CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_stat_dt)
                .setContentTitle(f.name + " рядом")
                .setContentText("Расстояние ≈ " + distanceM + " м")
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(openAppIntent())
                .build();
        notifyQuiet(ALERT_NOTIF_BASE + Math.abs(f.uid.hashCode() % 1000), n);
    }

    // ------------------------------------------------------------------ уведомления

    private boolean hasFineLocation() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void promoteToForeground(Notification n) {
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } catch (Exception e) {
            // ForegroundServiceStartNotAllowedException и т.п. — честно останавливаемся
            stopSelf();
        }
    }

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification(String text) {
        Intent stop = new Intent(this, LocationShareService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(this, DistanceTouchApp.CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_stat_dt)
                .setContentTitle("Distance Touch")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openAppIntent())
                .build();
    }

    private void updateNotification() {
        int sharingWith = 0;
        for (Friend f : friends.values()) if (f.shareLocation) sharingWith++;
        String text = sharingWith > 0
                ? "Ваша геолокация передаётся: " + sharingWith + " " + plural(sharingWith)
                : "Геолокация никому не передаётся (используется только на устройстве)";
        notifyQuiet(NOTIF_ID, buildNotification(text));
    }

    private static String plural(int n) {
        int m10 = n % 10, m100 = n % 100;
        if (m10 == 1 && m100 != 11) return "другу";
        return "друзьям";
    }

    @SuppressLint("MissingPermission")
    private void notifyQuiet(int id, Notification n) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(id, n);
        } catch (Exception ignored) { }
    }
}
