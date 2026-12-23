package com.distancetouch.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Color;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.annotation.RequiresApi;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.ListenerRegistration;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Хост WebView (интерфейс — assets/index.html) + «нативная» логика: вход, друзья, приглашения,
 * разрешения, запуск foreground-сервиса. WebView грузит ТОЛЬКО локальные ассеты.
 */
public class MainActivity extends AppCompatActivity implements StatusBus.Listener {
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static final String START_URL = ORIGIN + "/assets/index.html";
    private static final Pattern UID = Pattern.compile("^[A-Za-z0-9]{1,128}$");

    private WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private String currentUid;
    private ListenerRegistration friendsReg;
    private ListenerRegistration requestsReg;
    private List<ProfileRepo.Person> requests = new ArrayList<>();
    private String myPhoto = "";
    private ProfileRepo.Person found;
    private ActivityResultLauncher<String> photoLauncher;
    private List<Friend> friends = new ArrayList<>();
    private String pendingInviteToken;
    private boolean inviteBusy = false;
    /** Приглашение, которое пользователь ещё не принял и не отклонил (показывается карточкой в UI). */
    private Invite pendingInvite;
    private boolean acceptBusy = false;
    private boolean creatingInvite = false;
    private int inviteCreatedSeq = 0, friendAddedSeq = 0;
    private boolean receiversOn = false;
    private boolean pushScheduled = false;
    private ConnectivityManager.NetworkCallback netCallback;
    private final BroadcastReceiver providersReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pushState(); }
    };

    private ActivityResultLauncher<String[]> locationLauncher;
    private ActivityResultLauncher<String> notificationLauncher;

    private final FirebaseAuth.AuthStateListener authListener = a -> onAuthChanged();

    // ================================================================== lifecycle

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyThemeMode(AppSettings.load(this).theme);
        setContentView(R.layout.activity_main);

        photoLauncher = registerForActivityResult(new ActivityResultContracts.GetContent(), this::onPhotoPicked);
        locationLauncher = registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> {
            if (hasFineLocation()) {
                requestNotificationThenStart();
            } else {
                onLocationDenied();
            }
        });
        notificationLauncher = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            if (!granted) {
                toast("Уведомления отключены: индикатор работы сервиса может быть скрыт. Включите их в настройках приложения.");
            }
            startServiceNow();
        });

        setupWebView();
        preferHighRefreshRate();
        applySystemBars();
        // «Назад»: сначала даём странице закрыть шит / вернуться на «Главную», и только потом выходим.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (webView == null) { finish(); return; }
                webView.evaluateJavascript("window.DT&&window.DT.back?window.DT.back():false", value -> {
                    if (!"true".equals(value)) { setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); }
                });
            }
        });
        StatusBus.addListener(this);
        FirebaseAuth.getInstance().addAuthStateListener(authListener);
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerReceivers();
    }

    @Override
    protected void onStop() {
        // Приложение свёрнуто: не держим слушатели сети/GPS и не будим WebView.
        unregisterReceivers();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        resumeSharingIfEnabled();
        pushState();   // разрешения/GPS могли измениться, пока приложение было в фоне
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();   // останавливает таймеры и анимации страницы
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySystemBars();
        pushState();
    }

    // ================================================================== тема, сеть, GPS

    private void applyThemeMode(int theme) {
        int mode = theme == 1 ? AppCompatDelegate.MODE_NIGHT_NO
                : theme == 2 ? AppCompatDelegate.MODE_NIGHT_YES
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (AppCompatDelegate.getDefaultNightMode() != mode) AppCompatDelegate.setDefaultNightMode(mode);
    }

    private boolean isDarkNow() {
        int t = AppSettings.load(this).theme;
        if (t == 1) return false;
        if (t == 2) return true;
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private void applySystemBars() {
        boolean dark = isDarkNow();
        int bg = dark ? Color.parseColor("#0B0B0E") : Color.parseColor("#F5F5F7");
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setBackgroundColor(bg);
        if (webView != null) webView.setBackgroundColor(bg);
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setAppearanceLightStatusBars(!dark);
        c.setAppearanceLightNavigationBars(!dark);
    }

    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (SecurityException e) {
            return true;
        }
    }

    private boolean isGpsEnabled() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return lm.isLocationEnabled();
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void registerReceivers() {
        if (receiversOn) return;
        receiversOn = true;
        ContextCompat.registerReceiver(this, providersReceiver,
                new IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED);
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                netCallback = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network n) { handler.post(MainActivity.this::pushState); }
                    @Override public void onLost(Network n) { handler.post(MainActivity.this::pushState); }
                };
                cm.registerNetworkCallback(
                        new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), netCallback);
            }
        } catch (Exception e) {
            netCallback = null;
        }
        pushState();
    }

    private void unregisterReceivers() {
        if (!receiversOn) return;
        receiversOn = false;
        try { unregisterReceiver(providersReceiver); } catch (IllegalArgumentException ignored) { }
        if (netCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(netCallback);
            } catch (Exception ignored) { }
            netCallback = null;
        }
    }

    @Override
    protected void onDestroy() {
        StatusBus.removeListener(this);
        stopChat();
        FirebaseAuth.getInstance().removeAuthStateListener(authListener);
        if (friendsReg != null) friendsReg.remove();
        if (requestsReg != null) requestsReg.remove();
        handler.removeCallbacksAndMessages(null);
        if (webView != null) {
            webView.removeJavascriptInterface("Android");
            webView.destroy();
            webView = null;
        }
        // Сервис НЕ останавливаем: он работает по явной команде пользователя, пока горит уведомление.
        super.onDestroy();
    }

    @Override
    public void onStatusChanged() {
        pushState();
    }

    // ================================================================== WebView (жёсткая изоляция)

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void setupWebView() {
        webView = findViewById(R.id.webView);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);          // нужен для UI; контент — только наши ассеты
        s.setDomStorageEnabled(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setGeolocationEnabled(false);        // координаты идут только через нативный код
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setBlockNetworkLoads(true);          // вся сеть — только из Java (Firebase)
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                // Любая навигация, кроме наших ассетов, блокируется (ни браузер, ни внешние страницы).
                return !isOurUrl(r.getUrl());
            }

            @RequiresApi(Build.VERSION_CODES.O)
            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                if (webView != null) { webView.destroy(); webView = null; }
                recreate();
                return true;
            }
        });

        webView.addJavascriptInterface(new Bridge(), "Android");
        webView.loadUrl(START_URL);
    }

    private static boolean isOurUrl(Uri u) {
        return u != null && ("https".equals(u.getScheme()))
                && "appassets.androidplatform.net".equals(u.getHost())
                && u.getPath() != null && u.getPath().startsWith("/assets/");
    }

    private boolean isTrustedPage() {
        if (webView == null) return false;
        String url = webView.getUrl();
        return url != null && isOurUrl(Uri.parse(url));
    }

    // ================================================================== JS-мост

    /** Все методы — недоверенный вход: проверяем страницу-источник и валидируем каждый аргумент. */
    public final class Bridge {
        private void ui(Runnable r) {
            runOnUiThread(() -> { if (isTrustedPage()) r.run(); });
        }

        @JavascriptInterface public void ready() { ui(MainActivity.this::pushState); }

        @JavascriptInterface public void signIn() { ui(MainActivity.this::doSignIn); }

        @JavascriptInterface public void signUpNick(String nick, String pass) { ui(() -> authNick(nick, pass, true)); }

        @JavascriptInterface public void signInNick(String nick, String pass) { ui(() -> authNick(nick, pass, false)); }

        @JavascriptInterface public void signOut() { ui(MainActivity.this::doSignOut); }

        @JavascriptInterface public void createInvite() { ui(() -> doCreateInvite(false)); }

        /** mode: "share" — системное окно отправки, "copy" — в буфер обмена. */
        @JavascriptInterface public void createInviteEx(String mode) {
            final boolean copy = "copy".equals(mode);
            ui(() -> doCreateInvite(copy));
        }

        /** Принять приглашение, вставленное текстом (ссылка или сам токен). */
        @JavascriptInterface public void addByLink(String text) {
            if (text == null || text.length() > 600) { ui(() -> toast("Некорректная ссылка-приглашение.")); return; }
            final String t = text.trim();
            ui(() -> doAddByLink(t));
        }

        @JavascriptInterface public void acceptInvite() { ui(MainActivity.this::doAcceptPending); }

        @JavascriptInterface public void declineInvite() {
            ui(() -> { pendingInvite = null; pendingInviteToken = null; inviteBusy = false; pushState(); });
        }

        @JavascriptInterface public void saveName(String n) { ui(() -> doSaveName(n)); }
        @JavascriptInterface public void pickPhoto() { ui(() -> photoLauncher.launch("image/*")); }
        @JavascriptInterface public void findById(String code) { ui(() -> doFind(code)); }
        @JavascriptInterface public void sendRequest() { ui(MainActivity.this::doSendRequest); }
        @JavascriptInterface public void answerRequest(String uid, boolean ok) { ui(() -> doAnswer(uid, ok)); }
        @JavascriptInterface public void copyMyId() {
            ui(() -> {
                if (currentUid == null) return;
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("ID", ProfileRepo.code(currentUid)));
                toast("ID скопирован");
            });
        }

        @JavascriptInterface public void openChat(String uid) { ui(() -> doOpenChat(uid)); }
        @JavascriptInterface public void closeChat() { ui(MainActivity.this::stopChat); }
        @JavascriptInterface public void sendMessage(String uid, String text) { ui(() -> doSendMessage(uid, text)); }

        @JavascriptInterface public void haptic() {
            ui(() -> { if (webView != null) webView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); });
        }

        @JavascriptInterface public void openAppSettings() { ui(MainActivity.this::openSettings); }

        @JavascriptInterface public void openLocationSettings() {
            ui(() -> {
                try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
                catch (Exception e) { openSettings(); }
            });
        }

        @JavascriptInterface public void finishOnboarding() {
            ui(() -> { AppSettings.setOnboarded(MainActivity.this, true); pushState(); });
        }

        @JavascriptInterface public void removeFriend(String uid) {
            if (uid == null || !UID.matcher(uid).matches()) return;
            ui(() -> confirmRemoveFriend(uid));
        }

        @JavascriptInterface public void setShareWith(String uid, boolean on) {
            if (uid == null || !UID.matcher(uid).matches()) return;
            ui(() -> doSetShare(uid, on));
        }

        @JavascriptInterface public void toggleSharing(boolean on) {
            ui(() -> { if (on) startSharingFlow(); else stopSharing(); });
        }

        @JavascriptInterface public void saveSettings(String json) {
            final AppSettings s;
            try { s = AppSettings.fromJson(json); } catch (JSONException e) { return; }
            ui(() -> { s.save(MainActivity.this); applyThemeMode(s.theme); applySystemBars(); pushState(); });
        }

        @JavascriptInterface public void testVibration(int power) {
            ui(() -> {
                if (!AlertPlayer.hasVibrator(MainActivity.this)) { toast("На этом устройстве нет вибромотора."); return; }
                AlertPlayer.vibrate(MainActivity.this, power);
            });
        }

        @JavascriptInterface public void testSound(int volume, int tone) {
            ui(() -> AlertPlayer.playSound(MainActivity.this, Math.max(0, Math.min(100, volume)), Math.max(0, Math.min(2, tone))));
        }

        @JavascriptInterface public void deleteMyData() { ui(MainActivity.this::confirmDeleteData); }

    }

    // ================================================================== состояние → UI

    /** Склеивает частые обновления (GPS, статусы друзей) в одну отправку в WebView — меньше перерисовок. */
    private void pushState() {
        if (webView == null || pushScheduled) return;
        pushScheduled = true;
        handler.postDelayed(this::pushNow, 120);
    }

    private com.google.firebase.firestore.ListenerRegistration chatReg;

    private boolean isMyFriend(String uid) {
        for (Friend f : friends) if (f.uid.equals(uid)) return true;
        return false;
    }

    private void stopChat() {
        if (chatReg != null) { chatReg.remove(); chatReg = null; }
    }

    private void doOpenChat(String uid) {
        stopChat();
        if (currentUid == null || !isMyFriend(uid)) return;
        chatReg = ChatRepo.listen(currentUid, uid, new ChatRepo.Listener() {
            @Override public void onMessages(String json) {
                if (webView != null) webView.evaluateJavascript(
                        "window.DTChat&&window.DTChat.receive(" + JSONObject.quote(json) + ")", null);
            }
            @Override public void onError() { toast("Чат недоступен. Проверьте, опубликованы ли новые правила Firestore."); }
        });
    }

    private void doSendMessage(String uid, String text) {
        String t = text == null ? "" : text.trim();
        if (currentUid == null || !isMyFriend(uid) || t.isEmpty() || t.length() > 1000) return;
        ChatRepo.send(currentUid, uid, t, () -> toast("Сообщение не отправлено."));
    }

    private void pushNow() {
        pushScheduled = false;
        if (webView == null) return;
        try {
            String js = "window.DT&&window.DT.receive(" + JSONObject.quote(buildStateJson()) + ")";
            webView.evaluateJavascript(js, null);
        } catch (JSONException ignored) { }
    }

    private String buildStateJson() throws JSONException {
        FirebaseUser u = AuthManager.currentUser();
        boolean running = StatusBus.isServiceRunning();

        JSONArray arr = new JSONArray();
        for (Friend f : friends) {
            FriendStatus st = running ? StatusBus.get(f.uid) : null;
            String state = "idle";
            if (running) state = st == null ? "no_data" : st.state.name().toLowerCase(Locale.ROOT);
            JSONObject o = new JSONObject()
                    .put("uid", f.uid)
                    .put("name", f.name)
                    .put("shareLocation", f.shareLocation)
                    .put("status", state);
            if (st != null && st.state == FriendStatus.State.OK) {
                o.put("distance", st.distanceM).put("accuracy", st.accuracyM).put("inside", st.inside);
            }
            arr.put(o);
        }

        return new JSONObject()
                .put("signedIn", u != null)
                .put("userName", u == null ? "" : FirestoreRepo.safeName(u.getDisplayName()))
                .put("sharing", running)
                .put("uploading", StatusBus.isUploading())
                .put("gpsAvailable", StatusBus.isGpsAvailable())
                .put("hasVibrator", AlertPlayer.hasVibrator(this))
                .put("locationGranted", hasFineLocation())
                .put("onboarded", AppSettings.isOnboarded(this))
                .put("gpsEnabled", isGpsEnabled())
                .put("online", isOnline())
                .put("acceptBusy", acceptBusy)
                .put("creatingInvite", creatingInvite)
                .put("inviteCreatedSeq", inviteCreatedSeq)
                .put("friendAddedSeq", friendAddedSeq)
                .put("inviteFrom", pendingInvite == null ? "" : pendingInvite.ownerName)
                .put("waitingSignInForInvite", pendingInviteToken != null && u == null)
                .put("sharingWith", sharingCount())
                .put("settings", AppSettings.load(this).toJson())
                .put("friends", arr)
                .put("myId", u == null ? "" : ProfileRepo.code(u.getUid()))
                .put("myPhoto", myPhoto)
                .put("requests", requestsJson())
                .put("found", found == null ? JSONObject.NULL : personJson(found))
                .toString();
    }

    // ================================================================== профиль и поиск по ID

    private JSONObject personJson(ProfileRepo.Person p) throws JSONException {
        return new JSONObject().put("uid", p.uid).put("name", p.name).put("photo", p.photo);
    }

    private JSONArray requestsJson() throws JSONException {
        JSONArray a = new JSONArray();
        for (ProfileRepo.Person p : requests) a.put(personJson(p));
        return a;
    }

    private FirestoreRepo.Result<String> photoResult(String uid) {
        return new FirestoreRepo.Result<String>() {
            @Override public void onSuccess(String p) { if (uid.equals(currentUid)) { myPhoto = p; pushState(); } }
            @Override public void onError(String m) { toast(m); }
        };
    }

    private FirestoreRepo.Result<Void> done(String okText) {
        return new FirestoreRepo.Result<Void>() {
            @Override public void onSuccess(Void v) { if (okText != null) toast(okText); }
            @Override public void onError(String m) { toast(m); }
        };
    }

    private void doSaveName(String name) {
        FirebaseUser u = AuthManager.currentUser();
        String n = name == null ? "" : name.trim();
        if (u == null) return;
        if (n.length() < 2 || n.length() > 30) { toast("Ник: от 2 до 30 символов"); return; }
        u.updateProfile(new com.google.firebase.auth.UserProfileChangeRequest.Builder().setDisplayName(n).build())
                .addOnSuccessListener(v -> {
                    FirestoreRepo.ensureProfile(u.getUid(), n);
                    ProfileRepo.save(u.getUid(), n, myPhoto, photoResult(u.getUid()));
                    toast("Ник сохранён");
                    pushState();
                })
                .addOnFailureListener(e -> toast(FirestoreRepo.describe(e)));
    }

    private void onPhotoPicked(android.net.Uri uri) {
        FirebaseUser u = AuthManager.currentUser();
        if (uri == null || u == null) return;
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                android.graphics.BitmapFactory.decodeStream(in, null, o);
            }
            o.inSampleSize = Math.max(1, Math.min(o.outWidth, o.outHeight) / 384);
            o.inJustDecodeBounds = false;
            android.graphics.Bitmap b;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                b = android.graphics.BitmapFactory.decodeStream(in, null, o);
            }
            if (b == null) { toast("Не удалось открыть фото"); return; }
            b = android.media.ThumbnailUtils.extractThumbnail(b, 192, 192);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, out);
            String data = "data:image/jpeg;base64,"
                    + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP);
            ProfileRepo.save(u.getUid(), u.getDisplayName(), data, photoResult(u.getUid()));
        } catch (Exception e) {
            toast("Не удалось открыть фото");
        }
    }

    private void doFind(String code) {
        found = null;
        pushState();
        if (currentUid == null || code == null || !code.matches("[A-Z2-9]{8}")) { toast("ID состоит из 8 символов"); return; }
        if (code.equals(ProfileRepo.code(currentUid))) { toast("Это ваш собственный ID"); return; }
        ProfileRepo.find(code, new FirestoreRepo.Result<ProfileRepo.Person>() {
            @Override public void onSuccess(ProfileRepo.Person p) {
                if (p == null) toast("Человек с таким ID не найден");
                found = p;
                pushState();
            }
            @Override public void onError(String m) { toast(m); }
        });
    }

    private void doSendRequest() {
        FirebaseUser u = AuthManager.currentUser();
        if (u == null || found == null) return;
        for (Friend f : friends) if (f.uid.equals(found.uid)) { toast("Вы уже друзья"); return; }
        ProfileRepo.send(u.getUid(), u.getDisplayName(), myPhoto, found.uid, done("Заявка отправлена"));
        found = null;
        pushState();
    }

    private void doAnswer(String uid, boolean accept) {
        FirebaseUser u = AuthManager.currentUser();
        if (u == null) return;
        for (ProfileRepo.Person p : requests)
            if (p.uid.equals(uid)) {
                ProfileRepo.answer(u.getUid(), u.getDisplayName(), p, accept, done(accept ? "Друг добавлен" : null));
                return;
            }
    }

    private int sharingCount() {
        int n = 0;
        for (Friend f : friends) if (f.shareLocation) n++;
        return n;
    }

    // ================================================================== аутентификация

    private void authNick(String nick, String pass, boolean signUp) {
        AuthManager.Callback cb = new AuthManager.Callback() {
            @Override public void onSignedIn(FirebaseUser user) { /* AuthStateListener обновит экран */ }
            @Override public void onError(String message) { if (message != null) toast(message); }
        };
        if (signUp) AuthManager.signUpWithNick(nick, pass, cb);
        else AuthManager.signInWithNick(nick, pass, cb);
    }

    private void doSignIn() {
        AuthManager.signInWithGoogle(this, new AuthManager.Callback() {
            @Override public void onSignedIn(FirebaseUser user) { /* AuthStateListener обновит состояние */ }
            @Override public void onError(String message) { if (message != null) toast(message); }
        });
    }

    private void onAuthChanged() {
        FirebaseUser u = AuthManager.currentUser();
        String uid = u == null ? null : u.getUid();
        if (Objects.equals(uid, currentUid)) { pushState(); return; }
        currentUid = uid;

        if (friendsReg != null) { friendsReg.remove(); friendsReg = null; }
        friends = new ArrayList<>();
        if (requestsReg != null) { requestsReg.remove(); requestsReg = null; }
        requests = new ArrayList<>(); myPhoto = ""; found = null;

        if (u != null) {
            ProfileRepo.sync(uid, u.getDisplayName(), photoResult(uid));
            requestsReg = ProfileRepo.listen(uid, list -> { requests = list; pushState(); });
            FirestoreRepo.ensureProfile(uid, u.getDisplayName());
            friendsReg = FirestoreRepo.listenFriends(uid, list -> { friends = list; pushState(); });
            processPendingInvite();
        } else {
            stopChat();
            LocationShareService.setEnabled(this, false);
        stopService(new Intent(this, LocationShareService.class));
        }
        pushState();
    }

    /** Выход: сначала остановить сервис и удалить свою точку с сервера, и только потом разлогиниться. */
    private void doSignOut() {
        final String uid = currentUid;
        pendingInvite = null;
        LocationShareService.setEnabled(this, false);
        stopService(new Intent(this, LocationShareService.class));
        final boolean[] done = {false};
        final Runnable finish = () -> {
            if (done[0]) return;
            done[0] = true;
            AuthManager.signOut(getApplicationContext(), this::pushState);
        };
        if (uid != null) {
            FirestoreRepo.locationDoc(uid).delete().addOnCompleteListener(t -> finish.run());
            handler.postDelayed(finish, 4000);   // если нет сети — не зависаем
        } else {
            finish.run();
        }
    }

    // ================================================================== приглашения и друзья

    private void doCreateInvite(final boolean copy) {
        FirebaseUser u = AuthManager.currentUser();
        if (u == null) { toast("Сначала войдите через Google."); return; }
        if (!isOnline()) { toast("Нет подключения к интернету. Ссылку нельзя создать офлайн."); return; }
        if (creatingInvite) return;
        creatingInvite = true;
        pushState();
        FirestoreRepo.createInvite(u.getUid(), u.getDisplayName(), new FirestoreRepo.Result<String>() {
            @Override public void onSuccess(String token) {
                creatingInvite = false; inviteCreatedSeq++; pushState();
                String url = InviteLink.buildUrl(token);
                if (copy) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("Distance Touch", url));
                        toast("Ссылка скопирована. Она одноразовая и действует 24 часа.");
                    }
                    return;
                }
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "Добавь меня в друзья в Distance Touch (ссылка одноразовая, действует 24 часа):\n" + url);
                startActivity(Intent.createChooser(send, "Отправить приглашение"));
            }
            @Override public void onError(String message) { creatingInvite = false; toast(message); pushState(); }
        });
    }

    private void handleIntent(Intent i) {
        if (i == null || !Intent.ACTION_VIEW.equals(i.getAction())) return;
        Uri data = i.getData();
        if (data == null) return;
        String token = InviteLink.parseToken(data);
        i.setData(null);                       // не обрабатывать повторно при пересоздании
        if (token == null) { toast("Некорректная ссылка-приглашение."); return; }
        pendingInviteToken = token;
        processPendingInvite();
    }

    private void doAddByLink(String text) {
        String token = InviteLink.extract(text);
        if (token == null) { toast("Это не похоже на ссылку-приглашение Distance Touch."); return; }
        if (AuthManager.currentUser() == null) { toast("Сначала войдите через Google."); return; }
        if (!isOnline()) { toast("Нет подключения к интернету."); return; }
        pendingInviteToken = token;
        processPendingInvite();
    }

    private void processPendingInvite() {
        if (pendingInviteToken == null || inviteBusy) return;
        final FirebaseUser me = AuthManager.currentUser();
        if (me == null) { toast("Войдите через Google, чтобы принять приглашение."); return; }
        final String token = pendingInviteToken;
        pendingInviteToken = null;
        inviteBusy = true;

        FirestoreRepo.fetchInvite(token, new FirestoreRepo.Result<Invite>() {
            @Override public void onSuccess(Invite inv) {
                if (inv == null) { inviteBusy = false; toast("Приглашение не найдено."); return; }
                if (inv.ownerUid.equals(me.getUid())) { inviteBusy = false; toast("Это ваша собственная ссылка."); return; }
                if (inv.used) { inviteBusy = false; toast("Эта ссылка уже использована."); return; }
                if (inv.expiresAtMs < System.currentTimeMillis()) { inviteBusy = false; toast("Срок действия ссылки истёк."); return; }
                FirestoreRepo.isFriend(me.getUid(), inv.ownerUid, new FirestoreRepo.Result<Boolean>() {
                    @Override public void onSuccess(Boolean already) {
                        if (already) { inviteBusy = false; toast("Вы уже друзья."); return; }
                        inviteBusy = false;
                        pendingInvite = inv;      // решение принимает пользователь в карточке интерфейса
                        pushState();
                    }
                    @Override public void onError(String m) { inviteBusy = false; toast(m); }
                });
            }
            @Override public void onError(String m) { inviteBusy = false; toast(m); }
        });
    }

    private void doAcceptPending() {
        final Invite inv = pendingInvite;
        final FirebaseUser me = AuthManager.currentUser();
        if (inv == null || me == null || acceptBusy) return;
        acceptBusy = true;
        pushState();
        FirestoreRepo.acceptInvite(inv, me.getUid(), FirestoreRepo.safeName(me.getDisplayName()),
                new FirestoreRepo.Result<Void>() {
                    @Override public void onSuccess(Void v) {
                        acceptBusy = false; pendingInvite = null; friendAddedSeq++;
                        toast("Вы теперь друзья с «" + inv.ownerName + "».");
                        pushState();
                    }
                    @Override public void onError(String m) { acceptBusy = false; toast(m); pushState(); }
                });
    }

    private Friend findFriend(String uid) {
        for (Friend f : friends) if (f.uid.equals(uid)) return f;
        return null;
    }

    private void doSetShare(String uid, boolean on) {
        if (currentUid == null || findFriend(uid) == null) return;
        FirestoreRepo.setShareLocation(currentUid, uid, on, new FirestoreRepo.Result<Void>() {
            @Override public void onSuccess(Void v) {
                // Снимок friends обновит UI и сервис. Если передача ещё не запущена — сразу предлагаем её включить
                // (диалог согласия + разрешения), чтобы не нужно было отдельно искать главную кнопку.
                if (on && !StatusBus.isServiceRunning()) {
                    getWindow().getDecorView().postDelayed(() -> {
                        if (!isFinishing() && !StatusBus.isServiceRunning()) startSharingFlow();
                    }, 700);
                }
            }
            @Override public void onError(String m) { toast(m); pushState(); }
        });
    }

    private void confirmRemoveFriend(String uid) {
        final Friend f = findFriend(uid);
        if (f == null || currentUid == null) return;
        new AlertDialog.Builder(this)
                .setTitle("Удалить из друзей?")
                .setMessage("«" + f.name + "» больше не увидит вашу геолокацию, а вы — его.")
                .setPositiveButton("Удалить", (d, w) ->
                        FirestoreRepo.removeFriend(currentUid, f.uid, new FirestoreRepo.Result<Void>() {
                            @Override public void onSuccess(Void v) { }
                            @Override public void onError(String m) { toast(m); }
                        }))
                .setNegativeButton("Отмена", null)
                .show();
    }

    // ================================================================== передача геолокации: согласие → разрешения → сервис

    private boolean hasFineLocation() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void startSharingFlow() {
        if (AuthManager.currentUser() == null) { toast("Сначала войдите через Google."); return; }

        StringBuilder names = new StringBuilder();
        for (Friend f : friends) if (f.shareLocation) {
            if (names.length() > 0) names.append(", ");
            names.append(f.name);
        }
        String who = names.length() > 0
                ? "Ваша точная геолокация будет передаваться только: " + names + "."
                : "Сейчас вы никому не разрешили видеть свою геолокацию — она будет использоваться только на этом устройстве "
                  + "(для расчёта расстояния до друзей, которые делятся с вами).";

        new AlertDialog.Builder(this)
                .setTitle("Включить геолокацию?")
                .setMessage(who + "\n\n"
                        + "• Работает в фоне, пока в шторке горит уведомление «Distance Touch».\n"
                        + "• Хранится только последняя точка, без истории; при остановке она удаляется.\n"
                        + "• Продолжает работать после выхода из приложения. Выключить можно в приложении.\n"
                        + "• Выбрать, кому показывать геолокацию, можно в списке друзей.")
                .setPositiveButton("Включить", (d, w) -> afterConsent())
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void afterConsent() {
        if (hasFineLocation()) {
            requestNotificationThenStart();
        } else {
            locationLauncher.launch(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION});
        }
    }

    private void onLocationDenied() {
        pushState();
        boolean canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION);
        if (canAskAgain) {
            toast("Для расчёта расстояния в метрах нужна точная геолокация.");
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("Нужен доступ к точной геолокации")
                    .setMessage("Без «Точной» геолокации расстояние в метрах определить нельзя. "
                            + "Откройте настройки приложения → Разрешения → Геолокация → «Только при использовании» + «Точная».")
                    .setPositiveButton("Открыть настройки", (d, w) -> openSettings())
                    .setNegativeButton("Отмена", null)
                    .show();
        }
    }

    private void requestNotificationThenStart() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
        } else {
            startServiceNow();
        }
    }

    private void startServiceNow() {
        Intent i = new Intent(this, LocationShareService.class).setAction(LocationShareService.ACTION_START);
        try {
            ContextCompat.startForegroundService(this, i);
            askBatteryOnce();
        } catch (Exception e) {
            toast("Не удалось запустить фоновую службу: " + e.getMessage());
        }
    }

    /** Передача включена и не выключена в приложении, но сервис не работает (перезагрузка, выгрузка) — поднимаем. */
    private void resumeSharingIfEnabled() {
        if (!LocationShareService.isEnabled(this) || StatusBus.isServiceRunning()) return;
        if (FirebaseAuth.getInstance().getCurrentUser() == null
                || ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        try {
            ContextCompat.startForegroundService(this,
                    new Intent(this, LocationShareService.class).setAction(LocationShareService.ACTION_START));
        } catch (Exception ignored) { }
    }

    /** Один раз подсказываем снять ограничение батареи, иначе телефон усыпляет передачу в фоне. */
    private void askBatteryOnce() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        android.content.SharedPreferences sp = getSharedPreferences("hints", MODE_PRIVATE);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName()) || sp.getBoolean("battery", false)) return;
        sp.edit().putBoolean("battery", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Чтобы геолокация не засыпала")
                .setMessage("Откройте настройки приложения → Батарея (Контроль активности) → «Нет ограничений».")
                .setPositiveButton("Открыть настройки", (d, w) -> openSettings())
                .setNegativeButton("Позже", null)
                .show();
    }

    private void stopSharing() {
        LocationShareService.setEnabled(this, false);
        stopService(new Intent(this, LocationShareService.class));
    }

    private void openSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    // ================================================================== удаление данных

    private void confirmDeleteData() {
        final FirebaseUser u = AuthManager.currentUser();
        if (u == null) return;
        new AlertDialog.Builder(this)
                .setTitle("Удалить мои данные?")
                .setMessage("Будут удалены: ваш профиль, список друзей (у вас и у друзей), ваши приглашения, "
                        + "последняя геолокация и аккаунт Distance Touch. Это необратимо.")
                .setPositiveButton("Удалить", (d, w) -> doDeleteData(u))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void doDeleteData(final FirebaseUser u) {
        LocationShareService.setEnabled(this, false);
        stopService(new Intent(this, LocationShareService.class));
        FirestoreRepo.deleteAllMyData(u.getUid(), new ArrayList<>(friends), new FirestoreRepo.Result<Void>() {
            @Override public void onSuccess(Void v) {
                u.delete().addOnCompleteListener(t -> {
                    if (t.isSuccessful()) {
                        toast("Аккаунт и данные удалены.");
                    } else {
                        toast("Данные удалены. Для удаления аккаунта войдите заново и повторите действие.");
                    }
                    AuthManager.signOut(getApplicationContext(), MainActivity.this::pushState);
                });
            }
            @Override public void onError(String m) { toast(m); }
        });
    }

    // ================================================================== утилиты

    /** Уведомление в стиле iOS внутри страницы; если страница не готова или приложение в фоне — обычный Toast. */
    private void toast(final String text) {
        runOnUiThread(() -> {
            if (webView == null || !getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                Toast.makeText(this, text, Toast.LENGTH_LONG).show();
                return;
            }
            webView.evaluateJavascript("window.DT&&window.DT.toast?(window.DT.toast(" + JSONObject.quote(text) + "),true):false", value -> {
                if (!"true".equals(value)) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
            });
        });
    }

    /** Максимальная частота обновления экрана (90/120/144 Гц) без смены разрешения — анимации плавнее. */
    private void preferHighRefreshRate() {
        try {
            android.view.Display d = Build.VERSION.SDK_INT >= 30 ? getDisplay() : getWindowManager().getDefaultDisplay();
            if (d == null) return;
            android.view.Display.Mode cur = d.getMode(), best = cur;
            for (android.view.Display.Mode md : d.getSupportedModes()) {
                if (md.getPhysicalWidth() == cur.getPhysicalWidth() && md.getPhysicalHeight() == cur.getPhysicalHeight()
                        && md.getRefreshRate() > best.getRefreshRate()) best = md;
            }
            android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            lp.preferredRefreshRate = best.getRefreshRate();
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) { }
    }
}
