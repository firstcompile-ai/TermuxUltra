package com.termux.app;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Compact 48x48dp Carrom-physics floating circle with a detached dark-glass
 * thought bubble (2 connecting dots + rounded thought card).
 *
 * The main circle never stretches. All status text is parsed directly from
 * the active TerminalSession buffer (zero fake text).
 */
public final class FloatingTerminalService extends Service implements Choreographer.FrameCallback {

    private static final String LOG_TAG = "FloatingTerminalService";
    public static final String ACTION_CLOSE = "com.termuxultra.free.ACTION_CLOSE_FLOAT";
    private static final String PREFS_NAME = "termux_ultra_bubble_prefs";
    private static final String KEY_BUBBLE_ENABLED = "bubble_enabled";
    private static final String NOTIFICATION_CHANNEL_ID = "termux_ultra_bubble_channel";
    private static final int NOTIFICATION_ID = 1340;

    private static final int STATE_IDLE = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_DONE = 2;
    private static final int STATE_ERROR = 3;

    private static final int COLOR_BG_GLASS = Color.parseColor("#EB0B0C10");
    private static final int COLOR_RING_IDLE = Color.parseColor("#59FFFFFF");
    private static final int COLOR_RING_RUNNING = Color.parseColor("#FF60A5FA");
    private static final int COLOR_RING_DONE = Color.parseColor("#FF4ADE80");
    private static final int COLOR_RING_ERROR = Color.parseColor("#FFF87171");

    private static final int COLOR_BORDER_RUNNING = Color.parseColor("#6660A5FA");
    private static final int COLOR_BORDER_DONE = Color.parseColor("#664ADE80");
    private static final int COLOR_BORDER_ERROR = Color.parseColor("#73F87171");

    private static final Pattern ANSI_PATTERN = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern JUNK_CHARS_PATTERN = Pattern.compile("[\\u2800-\\u28FF\\u2500-\\u257F\\u2580-\\u259F\\u25A0-\\u25FF]+");

    private static volatile TerminalSession sTargetSession;
    private static volatile FloatingTerminalService sInstance;

    private WindowManager mWindowManager;
    private WindowManager.LayoutParams mParams;
    private WindowManager.LayoutParams mThoughtParams;
    private WindowManager.LayoutParams mDot1Params;
    private WindowManager.LayoutParams mDot2Params;
    private WindowManager.LayoutParams mDismissParams;

    // Main circle (fixed 48x48dp — never stretches)
    private FrameLayout mBubbleRoot;
    private GradientDrawable mBubbleBg;
    private TextView mIconView;
    private View mPulseRipple;
    private View mPulseDot;

    // Detached thought bubble + 2 connector dots (non-touchable)
    private LinearLayout mThoughtCard;
    private GradientDrawable mThoughtBg;
    private TextView mThoughtLabel;
    private TextView mThoughtText;

    private View mDot1;
    private GradientDrawable mDot1Bg;
    private View mDot2;
    private GradientDrawable mDot2Bg;

    // Bottom dismiss target ("×")
    private FrameLayout mDismissZone;
    private GradientDrawable mDismissBg;

    private int mScreenW;
    private int mScreenH;
    private int mMinY;
    private int mMaxY;
    private int mBubbleSizePx;
    private int mDot1SizePx;
    private int mDot2SizePx;

    // Carrom physics state
    private float mPosX;
    private float mPosY;
    private float mVelX;
    private float mVelY;
    private long mLastFrameNs;
    private boolean mPhysicsRunning = false;
    private boolean mDragging = false;
    private boolean mOverDismiss = false;

    // Thought / status state
    private int mState = STATE_IDLE;
    private boolean mThoughtVisible = false;
    private boolean mWasActive = false;
    private String mActiveText = "";
    private String mLastMeaningfulLine = "";
    private ObjectAnimator mPulseAnimator;
    private ObjectAnimator mRippleScaleX;
    private ObjectAnimator mRippleScaleY;
    private ObjectAnimator mRippleAlpha;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mParseRunnable = this::parseAndUpdateStatus;
    private final Runnable mIdleDoneRunnable = this::markDoneIfQuiet;
    private final Runnable mHideThoughtRunnable = this::hideThoughtToIdle;

    public static void setTargetSession(@Nullable TerminalSession session) {
        sTargetSession = session;
        final FloatingTerminalService svc = sInstance;
        if (svc != null && session != null) {
            svc.mMainHandler.post(svc::scheduleStatusParse);
        }
    }

    public static boolean isRunning() {
        return sInstance != null;
    }

    public static boolean isBubbleEnabledByUser(Context context) {
        if (context == null) return false;
        return context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_BUBBLE_ENABLED, false);
    }

    private static void setBubbleEnabledByUser(Context context, boolean enabled) {
        if (context == null) return;
        context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit().putBoolean(KEY_BUBBLE_ENABLED, enabled).apply();
    }

    public static void hideManually(Context context) {
        if (context == null) return;
        setBubbleEnabledByUser(context, false);
        try {
            Intent closeIntent = new Intent(context, FloatingTerminalService.class);
            closeIntent.setAction(ACTION_CLOSE);
            context.startService(closeIntent);
        } catch (Exception ignored) {
            stopIfRunning(context);
        }
    }

    public static void notifyTextChanged(@Nullable final TerminalSession changedSession) {
        final FloatingTerminalService svc = sInstance;
        if (svc == null || changedSession == null) return;
        if (sTargetSession == null) {
            sTargetSession = changedSession;
        } else if (sTargetSession != changedSession) {
            return;
        }
        svc.mMainHandler.post(svc::scheduleStatusParse);
    }

    public static void stopIfRunning(Context context) {
        if (sInstance != null && context != null) {
            try {
                context.stopService(new Intent(context, FloatingTerminalService.class));
            } catch (Exception ignored) {}
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CLOSE.equals(intent.getAction())) {
            dismissByUser();
            return START_NOT_STICKY;
        }

        // If Android restarted us with null intent after user already hid the bubble, stay stopped
        if (intent == null && !isBubbleEnabledByUser(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            setBubbleEnabledByUser(this, false);
            Toast.makeText(this, "Grant 'Display over other apps' permission first", Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        setBubbleEnabledByUser(this, true);
        startBubbleForeground();

        sInstance = this;
        if (mBubbleRoot == null) {
            buildOverlays();
        }
        if (sTargetSession != null) {
            mMainHandler.postDelayed(this::parseAndUpdateStatus, 140);
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // Keep floating bubble alive when user closes Termux Ultra from Recents
        if (isBubbleEnabledByUser(this)) {
            startBubbleForeground();
            if (mBubbleRoot == null) {
                buildOverlays();
            }
        }
    }

    private void startBubbleForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel channel = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Floating Bubble",
                    NotificationManager.IMPORTANCE_MIN
                );
                channel.setDescription("Keeps the Termux Ultra floating status bubble active");
                channel.setShowBadge(false);
                channel.enableLights(false);
                channel.enableVibration(false);
                channel.setSound(null, null);
                nm.createNotificationChannel(channel);
            }

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            Intent openIntent = new Intent(this, TermuxActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            PendingIntent openPi = PendingIntent.getActivity(this, 101, openIntent, piFlags);

            Intent hideIntent = new Intent(this, FloatingTerminalService.class);
            hideIntent.setAction(ACTION_CLOSE);
            PendingIntent hidePi = PendingIntent.getService(this, 102, hideIntent, piFlags);

            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
                : new Notification.Builder(this);

            builder.setSmallIcon(R.drawable.ic_service_notification)
                .setContentTitle("Termux Ultra bubble active")
                .setContentText("Drag bubble to × or tap Hide to remove")
                .setContentIntent(openPi)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Hide", hidePi);

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                builder.setPriority(Notification.PRIORITY_MIN);
            }

            startForeground(NOTIFICATION_ID, builder.build());
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to start foreground notification: " + e.getMessage());
        }
    }

    private void dismissByUser() {
        setBubbleEnabledByUser(this, false);
        try {
            stopForeground(true);
        } catch (Exception ignored) {}
        stopSelf();
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private int getStatusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(28);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void buildOverlays() {
        mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (mWindowManager == null) {
            stopSelf();
            return;
        }

        DisplayMetrics dm = getResources().getDisplayMetrics();
        mScreenW = dm.widthPixels;
        mScreenH = dm.heightPixels;
        mBubbleSizePx = dp(48);
        mDot1SizePx = dp(6);
        mDot2SizePx = dp(10);
        mMinY = getStatusBarHeight() + dp(8);
        mMaxY = mScreenH - mBubbleSizePx - dp(36);

        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        int nonTouchFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

        // 1. Main compact circle (48x48dp — fixed forever)
        mPosX = mScreenW - mBubbleSizePx - dp(14);
        mPosY = mScreenH * 0.32f;

        mParams = new WindowManager.LayoutParams(
            mBubbleSizePx,
            mBubbleSizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        mParams.gravity = Gravity.TOP | Gravity.START;
        mParams.x = Math.round(mPosX);
        mParams.y = Math.round(mPosY);

        mBubbleBg = new GradientDrawable();
        mBubbleBg.setShape(GradientDrawable.OVAL);
        mBubbleBg.setColor(COLOR_BG_GLASS);
        mBubbleBg.setStroke(dp(1.4f), COLOR_RING_IDLE);

        mBubbleRoot = new FrameLayout(this);
        mBubbleRoot.setBackground(mBubbleBg);
        mBubbleRoot.setElevation(dp(8));

        mIconView = new TextView(this);
        mIconView.setText(">_");
        mIconView.setTextColor(COLOR_RING_DONE);
        mIconView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        mIconView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mIconView.setGravity(Gravity.CENTER);
        mBubbleRoot.addView(mIconView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Breathing concentric ripple for running/thinking state
        GradientDrawable rippleBg = new GradientDrawable();
        rippleBg.setShape(GradientDrawable.OVAL);
        rippleBg.setColor(Color.parseColor("#3360A5FA"));
        mPulseRipple = new View(this);
        mPulseRipple.setBackground(rippleBg);
        mPulseRipple.setVisibility(View.GONE);
        mBubbleRoot.addView(mPulseRipple, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));

        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(COLOR_RING_RUNNING);
        mPulseDot = new View(this);
        mPulseDot.setBackground(dotBg);
        mPulseDot.setVisibility(View.GONE);
        mBubbleRoot.addView(mPulseDot, new FrameLayout.LayoutParams(dp(11), dp(11), Gravity.CENTER));

        mBubbleRoot.setOnTouchListener(new CarromTouchListener());

        // 2. Connector dot 1 (smaller, closer to circle)
        mDot1Params = new WindowManager.LayoutParams(
            mDot1SizePx, mDot1SizePx, overlayType, nonTouchFlags, PixelFormat.TRANSLUCENT);
        mDot1Params.gravity = Gravity.TOP | Gravity.START;
        mDot1Bg = new GradientDrawable();
        mDot1Bg.setShape(GradientDrawable.OVAL);
        mDot1Bg.setColor(COLOR_BG_GLASS);
        mDot1Bg.setStroke(dp(1f), COLOR_BORDER_RUNNING);
        mDot1 = new View(this);
        mDot1.setBackground(mDot1Bg);
        mDot1.setElevation(dp(6));
        mDot1.setAlpha(0f);
        mDot1.setVisibility(View.GONE);

        // 3. Connector dot 2 (larger, closer to thought card)
        mDot2Params = new WindowManager.LayoutParams(
            mDot2SizePx, mDot2SizePx, overlayType, nonTouchFlags, PixelFormat.TRANSLUCENT);
        mDot2Params.gravity = Gravity.TOP | Gravity.START;
        mDot2Bg = new GradientDrawable();
        mDot2Bg.setShape(GradientDrawable.OVAL);
        mDot2Bg.setColor(COLOR_BG_GLASS);
        mDot2Bg.setStroke(dp(1f), COLOR_BORDER_RUNNING);
        mDot2 = new View(this);
        mDot2.setBackground(mDot2Bg);
        mDot2.setElevation(dp(6));
        mDot2.setAlpha(0f);
        mDot2.setVisibility(View.GONE);

        // 4. Detached dark-glass thought card
        mThoughtParams = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            nonTouchFlags,
            PixelFormat.TRANSLUCENT
        );
        mThoughtParams.gravity = Gravity.TOP | Gravity.START;

        mThoughtBg = new GradientDrawable();
        mThoughtBg.setColor(COLOR_BG_GLASS);
        mThoughtBg.setCornerRadius(dp(16));
        mThoughtBg.setStroke(dp(1.1f), COLOR_BORDER_RUNNING);

        mThoughtCard = new LinearLayout(this);
        mThoughtCard.setOrientation(LinearLayout.VERTICAL);
        mThoughtCard.setBackground(mThoughtBg);
        mThoughtCard.setElevation(dp(8));
        mThoughtCard.setPadding(dp(12), dp(8), dp(12), dp(9));
        mThoughtCard.setAlpha(0f);
        mThoughtCard.setVisibility(View.GONE);

        mThoughtLabel = new TextView(this);
        mThoughtLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        mThoughtLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mThoughtLabel.setLetterSpacing(0.08f);
        mThoughtLabel.setSingleLine(true);
        mThoughtLabel.setTextColor(COLOR_RING_RUNNING);
        mThoughtCard.addView(mThoughtLabel, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mThoughtText = new TextView(this);
        mThoughtText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mThoughtText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mThoughtText.setTextColor(Color.parseColor("#FFF4F4F5"));
        mThoughtText.setMaxLines(2);
        mThoughtText.setEllipsize(TextUtils.TruncateAt.END);
        mThoughtText.setLineSpacing(dp(1.5f), 1.0f);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textLp.topMargin = dp(2);
        mThoughtCard.addView(mThoughtText, textLp);

        // 5. Bottom dismiss target ("×")
        int dismissSize = dp(58);
        mDismissParams = new WindowManager.LayoutParams(
            dismissSize,
            dismissSize,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        mDismissParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        mDismissParams.y = dp(42);

        mDismissBg = new GradientDrawable();
        mDismissBg.setShape(GradientDrawable.OVAL);
        mDismissBg.setColor(Color.parseColor("#CC141414"));
        mDismissBg.setStroke(dp(1.4f), Color.parseColor("#AAFFFFFF"));

        mDismissZone = new FrameLayout(this);
        mDismissZone.setBackground(mDismissBg);
        mDismissZone.setAlpha(0f);
        mDismissZone.setScaleX(0.6f);
        mDismissZone.setScaleY(0.6f);
        mDismissZone.setVisibility(View.GONE);

        TextView dismissIcon = new TextView(this);
        dismissIcon.setText("×");
        dismissIcon.setTextColor(Color.WHITE);
        dismissIcon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        dismissIcon.setGravity(Gravity.CENTER);
        mDismissZone.addView(dismissIcon, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        try {
            mWindowManager.addView(mDismissZone, mDismissParams);
            mWindowManager.addView(mDot1, mDot1Params);
            mWindowManager.addView(mDot2, mDot2Params);
            mWindowManager.addView(mThoughtCard, mThoughtParams);
            mWindowManager.addView(mBubbleRoot, mParams);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to add bubble overlay: " + e.getMessage());
            stopSelf();
        }
    }

    // ==================== 60/120 FPS Carrom Physics ====================

    private void startPhysics(float vx, float vy) {
        mVelX = clamp(vx, -4200f, 4200f);
        mVelY = clamp(vy, -4200f, 4200f);
        mLastFrameNs = 0L;
        if (!mPhysicsRunning) {
            mPhysicsRunning = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    private void stopPhysics() {
        if (mPhysicsRunning) {
            mPhysicsRunning = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!mPhysicsRunning || mBubbleRoot == null || mWindowManager == null) {
            mPhysicsRunning = false;
            return;
        }
        if (mLastFrameNs == 0L) {
            mLastFrameNs = frameTimeNanos;
            Choreographer.getInstance().postFrameCallback(this);
            return;
        }

        float dt = (frameTimeNanos - mLastFrameNs) / 1_000_000_000f;
        mLastFrameNs = frameTimeNanos;
        if (dt <= 0f || dt > 0.08f) dt = 0.016f;

        // Smooth carrom-board glide friction
        float damping = (float) Math.pow(0.085, dt);
        mVelX *= damping;
        mVelY *= damping;

        mPosX += mVelX * dt;
        mPosY += mVelY * dt;

        int maxX = Math.max(dp(6), mScreenW - mBubbleSizePx - dp(6));
        boolean bounced = false;
        final float restitution = 0.62f;

        if (mPosX < dp(6)) {
            mPosX = dp(6);
            mVelX = Math.abs(mVelX) * restitution;
            bounced = true;
        } else if (mPosX > maxX) {
            mPosX = maxX;
            mVelX = -Math.abs(mVelX) * restitution;
            bounced = true;
        }

        if (mPosY < mMinY) {
            mPosY = mMinY;
            mVelY = Math.abs(mVelY) * restitution;
            bounced = true;
        } else if (mPosY > mMaxY) {
            mPosY = mMaxY;
            mVelY = -Math.abs(mVelY) * restitution;
            bounced = true;
        }

        if (bounced && Math.hypot(mVelX, mVelY) > 260f) {
            try {
                mBubbleRoot.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } catch (Exception ignored) {}
        }

        mParams.x = Math.round(mPosX);
        mParams.y = Math.round(mPosY);
        try {
            mWindowManager.updateViewLayout(mBubbleRoot, mParams);
        } catch (Exception ignored) {
            stopPhysics();
            return;
        }

        if (Math.hypot(mVelX, mVelY) > 45f) {
            Choreographer.getInstance().postFrameCallback(this);
        } else {
            mPhysicsRunning = false;
            // Re-show active thought cleanly once the striker settles
            if (!mDragging && mState != STATE_IDLE && !mActiveText.isEmpty()) {
                showOrUpdateThought(mState, mActiveText);
            }
        }
    }

    private float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    // ==================== Live Real Status Parsing ====================

    private void scheduleStatusParse() {
        mMainHandler.removeCallbacks(mParseRunnable);
        mMainHandler.postDelayed(mParseRunnable, 220);
        mMainHandler.removeCallbacks(mIdleDoneRunnable);
        mMainHandler.postDelayed(mIdleDoneRunnable, 2600);
    }

    private void parseAndUpdateStatus() {
        TerminalSession session = sTargetSession;
        if (session == null || mBubbleRoot == null) return;
        TerminalEmulator emu = session.getEmulator();
        if (emu == null) return;
        TerminalBuffer screen = emu.getScreen();
        if (screen == null) return;

        String raw;
        try {
            int rows = emu.mRows;
            int cols = emu.mColumns;
            if (rows <= 0 || cols <= 0) return;
            raw = screen.getSelectedText(0, Math.max(0, rows - 20), Math.max(0, cols - 1), rows - 1, false);
        } catch (Exception ignored) {
            return;
        }

        if (raw == null || raw.trim().isEmpty()) return;

        String[] lines = raw.split("\\r?\\n");
        String bestLine = "";
        boolean isPromptAtBottom = false;

        for (int i = lines.length - 1; i >= 0; i--) {
            String cleaned = cleanTerminalLine(lines[i]);
            if (cleaned.isEmpty()) continue;

            if (bestLine.isEmpty() && isShellPrompt(cleaned)) {
                isPromptAtBottom = true;
                continue;
            }
            if (isShellPrompt(cleaned)) continue;

            bestLine = cleaned;
            break;
        }

        if (bestLine.isEmpty()) return;
        String lower = bestLine.toLowerCase(Locale.US);

        boolean looksError = lower.contains("error:") || lower.contains("failed") ||
            lower.contains("exception") || lower.contains("permission denied") ||
            lower.contains("context deadline exceeded") || lower.contains("fatal:") ||
            lower.contains("not found");

        if (looksError) {
            mWasActive = false;
            mLastMeaningfulLine = bestLine;
            applyState(STATE_ERROR, bestLine);
            mMainHandler.removeCallbacks(mHideThoughtRunnable);
            mMainHandler.postDelayed(mHideThoughtRunnable, 4500);
        } else if (isPromptAtBottom && mWasActive) {
            mWasActive = false;
            String doneMsg = mLastMeaningfulLine.isEmpty() ? bestLine : mLastMeaningfulLine;
            applyState(STATE_DONE, doneMsg);
            mMainHandler.removeCallbacks(mHideThoughtRunnable);
            mMainHandler.postDelayed(mHideThoughtRunnable, 3500);
        } else if (!isPromptAtBottom) {
            mWasActive = true;
            mLastMeaningfulLine = bestLine;
            applyState(STATE_RUNNING, bestLine);
            mMainHandler.removeCallbacks(mHideThoughtRunnable);
        }
    }

    private void markDoneIfQuiet() {
        if (!mWasActive) return;
        mWasActive = false;
        String doneMsg = mLastMeaningfulLine.isEmpty() ? "Command finished" : mLastMeaningfulLine;
        applyState(STATE_DONE, doneMsg);
        mMainHandler.removeCallbacks(mHideThoughtRunnable);
        mMainHandler.postDelayed(mHideThoughtRunnable, 3400);
    }

    private String cleanTerminalLine(String input) {
        if (input == null) return "";
        String s = ANSI_PATTERN.matcher(input).replaceAll("");
        s = JUNK_CHARS_PATTERN.matcher(s).replaceAll(" ");
        s = s.replace('\t', ' ').replaceAll("\\s{2,}", " ").trim();
        if (s.length() < 2) return "";
        if (s.replaceAll("[-=_*#~.|:;>+\\s]+", "").isEmpty()) return "";
        return s;
    }

    private boolean isShellPrompt(String line) {
        return line.equals("$") || line.equals("#") || line.endsWith(" $") ||
            line.endsWith(" #") || line.equals("~ $") || line.equals("~ #") ||
            line.matches("^\\S+\\s*[\\$#]$");
    }

    // ==================== Circle & Thought Bubble Visuals ====================

    private void applyState(int newState, String text) {
        mState = newState;
        mActiveText = text == null ? "" : text;

        int ringColor = COLOR_RING_IDLE;
        switch (newState) {
            case STATE_RUNNING: ringColor = COLOR_RING_RUNNING; break;
            case STATE_DONE: ringColor = COLOR_RING_DONE; break;
            case STATE_ERROR: ringColor = COLOR_RING_ERROR; break;
            default: break;
        }
        mBubbleBg.setStroke(dp(1.4f), ringColor);

        if (newState == STATE_RUNNING) {
            mIconView.setVisibility(View.GONE);
            mPulseRipple.setVisibility(View.VISIBLE);
            mPulseDot.setVisibility(View.VISIBLE);
            startPulse();
        } else {
            stopPulse();
            mPulseRipple.setVisibility(View.GONE);
            mPulseDot.setVisibility(View.GONE);
            mIconView.setVisibility(View.VISIBLE);
            if (newState == STATE_DONE) {
                mIconView.setText("✓");
                mIconView.setTextColor(COLOR_RING_DONE);
            } else if (newState == STATE_ERROR) {
                mIconView.setText("!");
                mIconView.setTextColor(COLOR_RING_ERROR);
            } else {
                mIconView.setText(">_");
                mIconView.setTextColor(COLOR_RING_DONE);
            }
        }

        if (!mDragging && !mPhysicsRunning && !mActiveText.isEmpty() && newState != STATE_IDLE) {
            showOrUpdateThought(newState, mActiveText);
        }
    }

    private void showOrUpdateThought(int state, String text) {
        if (mThoughtCard == null || mDot1 == null || mDot2 == null || mWindowManager == null) return;

        int borderColor;
        int accentColor;
        String label;
        switch (state) {
            case STATE_RUNNING:
                borderColor = COLOR_BORDER_RUNNING;
                accentColor = COLOR_RING_RUNNING;
                label = "● THINKING";
                break;
            case STATE_DONE:
                borderColor = COLOR_BORDER_DONE;
                accentColor = COLOR_RING_DONE;
                label = "✓ DONE";
                break;
            case STATE_ERROR:
                borderColor = COLOR_BORDER_ERROR;
                accentColor = COLOR_RING_ERROR;
                label = "! ERROR";
                break;
            default:
                return;
        }

        mThoughtBg.setStroke(dp(1.1f), borderColor);
        mDot1Bg.setStroke(dp(1f), borderColor);
        mDot2Bg.setStroke(dp(1f), borderColor);
        mThoughtLabel.setText(label);
        mThoughtLabel.setTextColor(accentColor);

        String prevText = mThoughtText.getText() == null ? "" : mThoughtText.getText().toString();
        boolean changed = !text.equals(prevText);
        mThoughtText.setText(text);

        positionThoughtAndDots();

        if (!mThoughtVisible) {
            mThoughtVisible = true;
            mDot1.setVisibility(View.VISIBLE);
            mDot2.setVisibility(View.VISIBLE);
            mThoughtCard.setVisibility(View.VISIBLE);

            mDot1.animate().cancel();
            mDot2.animate().cancel();
            mThoughtCard.animate().cancel();

            mDot1.setAlpha(0f);
            mDot1.setScaleX(0.3f);
            mDot1.setScaleY(0.3f);
            mDot2.setAlpha(0f);
            mDot2.setScaleX(0.3f);
            mDot2.setScaleY(0.3f);
            mThoughtCard.setAlpha(0f);
            mThoughtCard.setScaleX(0.76f);
            mThoughtCard.setScaleY(0.76f);

            mDot1.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(170).setStartDelay(0)
                .setInterpolator(new OvershootInterpolator(1.4f))
                .start();

            mDot2.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(190).setStartDelay(55)
                .setInterpolator(new OvershootInterpolator(1.3f))
                .start();

            mThoughtCard.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(230).setStartDelay(100)
                .setInterpolator(new OvershootInterpolator(1.05f))
                .start();
        } else if (changed) {
            // Subtle fresh-thought text slide + fade
            mThoughtText.animate().cancel();
            mThoughtText.setAlpha(0.25f);
            mThoughtText.setTranslationY(dp(4));
            mThoughtText.animate()
                .alpha(1f).translationY(0f)
                .setDuration(190)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        }
    }

    private void positionThoughtAndDots() {
        int maxCardW = Math.min(dp(208), mScreenW - dp(24));
        mThoughtText.setMaxWidth(maxCardW - dp(24));
        mThoughtCard.measure(
            View.MeasureSpec.makeMeasureSpec(maxCardW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(mScreenH / 3, View.MeasureSpec.AT_MOST)
        );
        int cardW = Math.max(dp(96), Math.min(maxCardW, mThoughtCard.getMeasuredWidth()));
        int cardH = Math.max(dp(44), mThoughtCard.getMeasuredHeight());

        float cx = mPosX + mBubbleSizePx / 2f;
        float cy = mPosY + mBubbleSizePx / 2f;
        boolean onLeftHalf = cx < mScreenW / 2f;
        boolean showBelow = mPosY < (mMinY + cardH + dp(26));

        // Vertical placement of card & dots
        int cardY;
        float d1y, d2y;
        if (showBelow) {
            cardY = Math.round(mPosY + mBubbleSizePx + dp(22));
            d1y = mPosY + mBubbleSizePx + dp(3);
            d2y = mPosY + mBubbleSizePx + dp(10);
        } else {
            cardY = Math.round(mPosY - cardH - dp(22));
            d1y = mPosY - dp(9);
            d2y = mPosY - dp(20);
        }
        cardY = Math.round(clamp(cardY, mMinY, Math.max(mMinY, mScreenH - cardH - dp(16))));

        // Horizontal placement (opens away from nearest screen edge)
        int cardX;
        float d1x, d2x;
        if (onLeftHalf) {
            cardX = Math.round(mPosX + dp(10));
            d1x = cx + dp(4) - mDot1SizePx / 2f;
            d2x = cx + dp(14) - mDot2SizePx / 2f;
        } else {
            cardX = Math.round(mPosX + mBubbleSizePx - cardW - dp(10));
            d1x = cx - dp(4) - mDot1SizePx / 2f;
            d2x = cx - dp(14) - mDot2SizePx / 2f;
        }
        cardX = Math.round(clamp(cardX, dp(10), Math.max(dp(10), mScreenW - cardW - dp(10))));

        // Set pivot toward the connecting dots so pop animation springs right out of the circle
        mThoughtCard.setPivotX(onLeftHalf ? cardW * 0.22f : cardW * 0.78f);
        mThoughtCard.setPivotY(showBelow ? 0f : cardH);

        mThoughtParams.width = cardW;
        mThoughtParams.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        mThoughtParams.x = cardX;
        mThoughtParams.y = cardY;

        mDot1Params.x = Math.round(clamp(d1x, dp(6), mScreenW - mDot1SizePx - dp(6)));
        mDot1Params.y = Math.round(clamp(d1y, mMinY, mScreenH - mDot1SizePx - dp(6)));

        mDot2Params.x = Math.round(clamp(d2x, dp(6), mScreenW - mDot2SizePx - dp(6)));
        mDot2Params.y = Math.round(clamp(d2y, mMinY, mScreenH - mDot2SizePx - dp(6)));

        try {
            mWindowManager.updateViewLayout(mDot1, mDot1Params);
            mWindowManager.updateViewLayout(mDot2, mDot2Params);
            mWindowManager.updateViewLayout(mThoughtCard, mThoughtParams);
        } catch (Exception ignored) {}
    }

    private void hideThoughtOnly() {
        if (!mThoughtVisible) return;
        mThoughtVisible = false;
        if (mThoughtCard != null) {
            mThoughtCard.animate().cancel();
            mThoughtCard.animate()
                .alpha(0f).scaleX(0.8f).scaleY(0.8f)
                .setDuration(140)
                .withEndAction(() -> {
                    if (!mThoughtVisible && mThoughtCard != null) {
                        mThoughtCard.setVisibility(View.GONE);
                    }
                }).start();
        }
        if (mDot2 != null) {
            mDot2.animate().cancel();
            mDot2.animate().alpha(0f).setDuration(110).setStartDelay(20)
                .withEndAction(() -> {
                    if (!mThoughtVisible && mDot2 != null) mDot2.setVisibility(View.GONE);
                }).start();
        }
        if (mDot1 != null) {
            mDot1.animate().cancel();
            mDot1.animate().alpha(0f).setDuration(90).setStartDelay(40)
                .withEndAction(() -> {
                    if (!mThoughtVisible && mDot1 != null) mDot1.setVisibility(View.GONE);
                }).start();
        }
    }

    private void hideThoughtToIdle() {
        hideThoughtOnly();
        mState = STATE_IDLE;
        mActiveText = "";
        stopPulse();
        if (mPulseRipple != null) mPulseRipple.setVisibility(View.GONE);
        if (mPulseDot != null) mPulseDot.setVisibility(View.GONE);
        if (mIconView != null) {
            mIconView.setVisibility(View.VISIBLE);
            mIconView.setText(">_");
            mIconView.setTextColor(COLOR_RING_DONE);
        }
        if (mBubbleBg != null) {
            mBubbleBg.setStroke(dp(1.4f), COLOR_RING_IDLE);
        }
    }

    private void startPulse() {
        if (mPulseAnimator != null && mPulseAnimator.isRunning()) return;
        mPulseAnimator = ObjectAnimator.ofFloat(mPulseDot, "alpha", 1f, 0.45f);
        mPulseAnimator.setDuration(600);
        mPulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        mPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        mPulseAnimator.start();

        mRippleScaleX = ObjectAnimator.ofFloat(mPulseRipple, "scaleX", 0.7f, 1.45f);
        mRippleScaleX.setDuration(1100);
        mRippleScaleX.setRepeatCount(ValueAnimator.INFINITE);
        mRippleScaleX.start();

        mRippleScaleY = ObjectAnimator.ofFloat(mPulseRipple, "scaleY", 0.7f, 1.45f);
        mRippleScaleY.setDuration(1100);
        mRippleScaleY.setRepeatCount(ValueAnimator.INFINITE);
        mRippleScaleY.start();

        mRippleAlpha = ObjectAnimator.ofFloat(mPulseRipple, "alpha", 0.75f, 0f);
        mRippleAlpha.setDuration(1100);
        mRippleAlpha.setRepeatCount(ValueAnimator.INFINITE);
        mRippleAlpha.start();
    }

    private void stopPulse() {
        if (mPulseAnimator != null) { mPulseAnimator.cancel(); mPulseAnimator = null; }
        if (mRippleScaleX != null) { mRippleScaleX.cancel(); mRippleScaleX = null; }
        if (mRippleScaleY != null) { mRippleScaleY.cancel(); mRippleScaleY = null; }
        if (mRippleAlpha != null) { mRippleAlpha.cancel(); mRippleAlpha = null; }
        if (mPulseDot != null) mPulseDot.setAlpha(1f);
        if (mPulseRipple != null) {
            mPulseRipple.setScaleX(1f);
            mPulseRipple.setScaleY(1f);
            mPulseRipple.setAlpha(0f);
        }
    }

    private void showDismissZone(boolean show) {
        if (mDismissZone == null) return;
        if (show) {
            mDismissZone.setVisibility(View.VISIBLE);
            mDismissZone.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start();
        } else {
            mDismissZone.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(150)
                .withEndAction(() -> {
                    if (mDismissZone != null) mDismissZone.setVisibility(View.GONE);
                }).start();
        }
    }

    private void openFullApp() {
        // Keep the bubble visible while bringing Termux Ultra to front
        Intent i = new Intent(this, TermuxActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(i);
    }

    private final class CarromTouchListener implements View.OnTouchListener {
        private VelocityTracker mVelocityTracker;
        private float mStartRawX, mStartRawY;
        private float mStartPosX, mStartPosY;
        private long mDownTime;
        private boolean mMoved;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    stopPhysics();
                    mDragging = true;
                    mMoved = false;
                    mDownTime = System.currentTimeMillis();
                    mStartRawX = e.getRawX();
                    mStartRawY = e.getRawY();
                    mStartPosX = mPosX;
                    mStartPosY = mPosY;
                    if (mVelocityTracker != null) mVelocityTracker.recycle();
                    mVelocityTracker = VelocityTracker.obtain();
                    mVelocityTracker.addMovement(e);

                    // Playful squish + tuck thought away while sliding striker
                    mBubbleRoot.animate().scaleX(0.91f).scaleY(0.91f).setDuration(90).start();
                    hideThoughtOnly();
                    showDismissZone(true);
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (mVelocityTracker != null) {
                        MotionEvent copy = MotionEvent.obtain(e);
                        copy.setLocation(e.getRawX(), e.getRawY());
                        mVelocityTracker.addMovement(copy);
                        copy.recycle();
                    }
                    float dx = e.getRawX() - mStartRawX;
                    float dy = e.getRawY() - mStartRawY;
                    if (Math.hypot(dx, dy) > dp(8)) mMoved = true;

                    mPosX = mStartPosX + dx;
                    mPosY = clamp(mStartPosY + dy, mMinY - dp(12), mScreenH - mBubbleSizePx);
                    mParams.x = Math.round(mPosX);
                    mParams.y = Math.round(mPosY);
                    try {
                        mWindowManager.updateViewLayout(mBubbleRoot, mParams);
                    } catch (Exception ignored) {}

                    float centerX = mPosX + mBubbleSizePx / 2f;
                    float centerY = mPosY + mBubbleSizePx / 2f;
                    float dismissX = mScreenW / 2f;
                    float dismissY = mScreenH - dp(71);
                    boolean nowOver = Math.hypot(centerX - dismissX, centerY - dismissY) < dp(64);
                    if (nowOver != mOverDismiss) {
                        mOverDismiss = nowOver;
                        if (nowOver) {
                            mDismissBg.setColor(Color.parseColor("#DDE11D48"));
                            mDismissZone.animate().scaleX(1.22f).scaleY(1.22f).setDuration(120).start();
                            try { mBubbleRoot.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); } catch (Exception ignored) {}
                        } else {
                            mDismissBg.setColor(Color.parseColor("#CC141414"));
                            mDismissZone.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        }
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mDragging = false;
                    mBubbleRoot.animate().scaleX(1f).scaleY(1f).setDuration(160)
                        .setInterpolator(new OvershootInterpolator(1.5f)).start();

                    if (mOverDismiss) {
                        mOverDismiss = false;
                        showDismissZone(false);
                        dismissByUser();
                        return true;
                    }
                    showDismissZone(false);

                    float vx = 0f, vy = 0f;
                    if (mVelocityTracker != null) {
                        mVelocityTracker.computeCurrentVelocity(1000);
                        vx = mVelocityTracker.getXVelocity();
                        vy = mVelocityTracker.getYVelocity();
                        mVelocityTracker.recycle();
                        mVelocityTracker = null;
                    }

                    long elapsed = System.currentTimeMillis() - mDownTime;
                    if (!mMoved && elapsed < 350) {
                        openFullApp();
                        return true;
                    }

                    if (Math.hypot(vx, vy) > 160f) {
                        startPhysics(vx, vy);
                    } else if (mState != STATE_IDLE && !mActiveText.isEmpty()) {
                        showOrUpdateThought(mState, mActiveText);
                    }
                    return true;

                default:
                    return false;
            }
        }
    }

    private void safeRemoveView(@Nullable View view) {
        if (view != null && mWindowManager != null && view.getParent() != null) {
            try {
                mWindowManager.removeView(view);
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopPhysics();
        stopPulse();
        mMainHandler.removeCallbacksAndMessages(null);
        safeRemoveView(mBubbleRoot);
        safeRemoveView(mThoughtCard);
        safeRemoveView(mDot1);
        safeRemoveView(mDot2);
        safeRemoveView(mDismissZone);
        mBubbleRoot = null;
        mThoughtCard = null;
        mDot1 = null;
        mDot2 = null;
        mDismissZone = null;
        if (sInstance == this) sInstance = null;
    }
}
