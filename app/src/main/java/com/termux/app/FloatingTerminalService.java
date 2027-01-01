package com.termux.app;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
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
import android.view.animation.LinearInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.util.Locale;
import java.util.Random;
import java.util.regex.Pattern;

/**
 * Playful, zero-text floating REAL ROBOT HEAD buddy for Termux Ultra.
 * Hardware-accelerated custom Canvas silhouette with metallic-obsidian head,
 * side ear pods, springy velocity-bending antenna + glowing LED bulb, glossy
 * curved OLED visor, expressive eyes (blinks, winks, glances, catchlights),
 * animated mouths (talking LED bars, big happy grin, surprised "O", error
 * zigzag), cheek blushes, sleepy mode, head-tilt on Carrom glide, and
 * wall-bounce surprise reactions.
 *
 * Stays alive across app minimize, reopen, and Recents swipe-close until manually
 * removed (drag to ×, notification Hide action, or drawer/menu toggle).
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

    private static final int EXPR_NORMAL = 0;
    private static final int EXPR_THINKING = 1;
    private static final int EXPR_SCANNING = 2;
    private static final int EXPR_FOCUSED = 3;
    private static final int EXPR_HAPPY = 4;
    private static final int EXPR_ERROR = 5;
    private static final int EXPR_SURPRISED = 6;
    private static final int EXPR_WINK = 7;
    private static final int EXPR_SLEEPY = 8;

    private static final int COLOR_BLUE = Color.parseColor("#FF60A5FA");
    private static final int COLOR_CYAN = Color.parseColor("#FF67E8F9");
    private static final int COLOR_GREEN = Color.parseColor("#FF4ADE80");
    private static final int COLOR_RED = Color.parseColor("#FFF87171");
    private static final int COLOR_BLUSH_HAPPY = Color.parseColor("#66FB7185");
    private static final int COLOR_MINT_EYE = Color.parseColor("#FFE6FFF1");

    private static final long IDLE_DONE_NORMAL_MS = 4500L;
    private static final long IDLE_DONE_TUI_MS = 12000L;
    private static final long SLEEPY_AFTER_IDLE_MS = 45000L;

    private static final Pattern ANSI_PATTERN = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern JUNK_CHARS_PATTERN = Pattern.compile("[\\u2800-\\u28FF\\u2500-\\u257F\\u2580-\\u259F\\u25A0-\\u25FF\\u2502\\u2503\\u256D-\\u2570]+");
    private static final Pattern LEADING_BULLET_PATTERN = Pattern.compile("^[•·▸▹►▶❯›>\\-*+]+\\s*");
    private static final Pattern TOKEN_COUNTER_PATTERN = Pattern.compile("^\\d+(\\.\\d+)?[kKmM]?\\s*/\\s*\\d+(\\.\\d+)?[kKmM]?(\\s+tokens?)?.*$");

    private static volatile TerminalSession sTargetSession;
    private static volatile FloatingTerminalService sInstance;

    private WindowManager mWindowManager;
    private WindowManager.LayoutParams mParams;
    private WindowManager.LayoutParams mDismissParams;

    // Pure real robot head view (ZERO text anywhere)
    private RobotHeadView mRobotView;

    // Bottom dismiss target ("×") shown only while dragging
    private FrameLayout mDismissZone;
    private GradientDrawable mDismissBg;

    private int mScreenW;
    private int mScreenH;
    private int mMinY;
    private int mMaxY;
    private int mWindowSizePx;

    // Carrom physics state
    private float mPosX;
    private float mPosY;
    private float mVelX;
    private float mVelY;
    private long mLastFrameNs;
    private boolean mPhysicsRunning = false;
    private boolean mDragging = false;
    private boolean mOverDismiss = false;

    // Robot mood & expression state
    private int mState = STATE_IDLE;
    private int mExpression = EXPR_NORMAL;
    private int mSavedExpression = EXPR_NORMAL;
    private boolean mWasActive = false;
    private boolean mInTuiSession = false;
    private String mLastMeaningfulLine = "";
    private final Random mRandom = new Random();

    // Animators
    private ValueAnimator mBreathAnimator;
    private ValueAnimator mBlinkAnimator;
    private ValueAnimator mGlanceAnimator;
    private ValueAnimator mScanAnimator;
    private ValueAnimator mTalkAnimator;
    private ValueAnimator mShakeAnimator;
    private ValueAnimator mBounceAnimator;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mParseRunnable = this::parseAndUpdateStatus;
    private final Runnable mIdleDoneRunnable = this::markDoneIfQuiet;
    private final Runnable mHideToIdleRunnable = this::resetToIdle;
    private final Runnable mBlinkLoopRunnable = this::performNaturalLife;
    private final Runnable mIdleGlanceRunnable = this::performIdleGlance;
    private final Runnable mClearTempExprRunnable = this::restoreFromTempExpr;
    private final Runnable mGoSleepyRunnable = this::enterSleepyMode;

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
        if (mRobotView == null) {
            buildOverlays();
            startOrganicLife();
        }
        if (sTargetSession != null) {
            mMainHandler.postDelayed(this::parseAndUpdateStatus, 140);
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (isBubbleEnabledByUser(this)) {
            startBubbleForeground();
            if (mRobotView == null) {
                buildOverlays();
                startOrganicLife();
            }
        }
    }

    private void startBubbleForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel channel = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Floating Robot",
                    NotificationManager.IMPORTANCE_MIN
                );
                channel.setDescription("Keeps the Termux Ultra floating robot buddy active");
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
                .setContentTitle("Termux Ultra robot active")
                .setContentText("Drag robot to × or tap Hide to remove")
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

    private float dpf(float value) {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private int dp(float value) {
        return Math.round(dpf(value));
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
        mWindowSizePx = dp(72); // Room for ears, springy antenna, glow, shake & head tilt
        mMinY = getStatusBarHeight() + dp(2);
        mMaxY = mScreenH - mWindowSizePx - dp(24);

        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        mPosX = mScreenW - mWindowSizePx - dp(4);
        mPosY = mScreenH * 0.34f;

        mParams = new WindowManager.LayoutParams(
            mWindowSizePx,
            mWindowSizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        mParams.gravity = Gravity.TOP | Gravity.START;
        mParams.x = Math.round(mPosX);
        mParams.y = Math.round(mPosY);

        mRobotView = new RobotHeadView(this);
        mRobotView.setOnTouchListener(new CarromTouchListener());

        // Bottom dismiss target ("×")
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
            mWindowManager.addView(mRobotView, mParams);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to add robot overlay: " + e.getMessage());
            stopSelf();
        }
    }

    // ==================== Real Animated Robot Head Canvas ====================

    private final class RobotHeadView extends View {
        private final Paint mHeadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHeadRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mEarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mVisorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mAntennaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBulbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mEyePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mEyeGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mSparklePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mMouthPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBlushPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final RectF mHeadRect = new RectF();
        private final RectF mEarRect = new RectF();
        private final RectF mVisorRect = new RectF();
        private final RectF mEyeRect = new RectF();
        private final RectF mBarRect = new RectF();
        private final Path mPath = new Path();
        private final Path mSheenPath = new Path();

        private float mBreath = 0f;       // 0..1 gentle breathing float & LED pulse
        private float mBlinkScale = 1f;   // 1 = open, 0.1 = closed
        private float mLookX = 0f;        // dp offset
        private float mLookY = 0f;        // dp offset
        private float mShakeX = 0f;       // dp shake offset
        private float mTiltDeg = 0f;      // dynamic carrom head tilt
        private float mAntennaBend = 0f;  // dp horizontal sway of antenna tip
        private float mTalkPhase = 0f;    // 0..2*PI animated equalizer mouth
        private float mHopY = 0f;         // dp happy vertical hop
        private boolean mShaderReady = false;

        RobotHeadView(Context context) {
            super(context);

            mHeadPaint.setStyle(Paint.Style.FILL);
            mHeadRimPaint.setStyle(Paint.Style.STROKE);
            mEarPaint.setStyle(Paint.Style.FILL);
            mEarPaint.setColor(Color.parseColor("#FF2A3140"));

            mVisorPaint.setStyle(Paint.Style.FILL);
            mVisorPaint.setColor(Color.parseColor("#FF06080D"));

            mSheenPaint.setStyle(Paint.Style.FILL);
            mSheenPaint.setColor(Color.parseColor("#16FFFFFF"));

            mGlowPaint.setStyle(Paint.Style.STROKE);
            mGlowPaint.setStrokeCap(Paint.Cap.ROUND);

            mAntennaPaint.setStyle(Paint.Style.STROKE);
            mAntennaPaint.setStrokeCap(Paint.Cap.ROUND);
            mAntennaPaint.setColor(Color.parseColor("#FF3B4354"));

            mBulbPaint.setStyle(Paint.Style.FILL);
            mEyePaint.setStyle(Paint.Style.FILL);
            mEyeGlowPaint.setStyle(Paint.Style.FILL);

            mSparklePaint.setStyle(Paint.Style.FILL);
            mSparklePaint.setColor(Color.parseColor("#E6FFFFFF"));

            mMouthPaint.setStyle(Paint.Style.STROKE);
            mMouthPaint.setStrokeCap(Paint.Cap.ROUND);
            mMouthPaint.setStrokeJoin(Paint.Join.ROUND);

            mBlushPaint.setStyle(Paint.Style.FILL);
            mShadowPaint.setStyle(Paint.Style.FILL);
            mShadowPaint.setColor(Color.parseColor("#38000000"));
        }

        void setBreath(float b) { mBreath = b; invalidate(); }
        void setBlinkScale(float s) { mBlinkScale = s; invalidate(); }
        void setLookX(float x) { mLookX = x; invalidate(); }
        void setLookY(float y) { mLookY = y; invalidate(); }
        void setShakeX(float x) { mShakeX = x; invalidate(); }
        void setTiltDeg(float deg) { mTiltDeg = deg; invalidate(); }
        void setAntennaBend(float bend) { mAntennaBend = bend; invalidate(); }
        void setTalkPhase(float p) { mTalkPhase = p; invalidate(); }
        void setHopY(float y) { mHopY = y; invalidate(); }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float baseHeadCy = getHeight() / 2f + dpf(4.5f);
            float breathFloatY = (mBreath - 0.5f) * dpf(2.2f);
            float cy = baseHeadCy + breathFloatY - dpf(mHopY);

            float headW = dpf(46f);
            float headH = dpf(36f);
            float headR = dpf(14.5f);

            if (!mShaderReady) {
                mHeadPaint.setShader(new LinearGradient(
                    0f, baseHeadCy - headH / 2f, 0f, baseHeadCy + headH / 2f,
                    new int[]{Color.parseColor("#FF2E3545"), Color.parseColor("#FF151922"), Color.parseColor("#FF0B0E14")},
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP
                ));
                mShaderReady = true;
            }

            // Pick accent color by real terminal state
            int accent;
            int eyeColor;
            int rimColor;
            if (mState == STATE_RUNNING) {
                accent = (mExpression == EXPR_SCANNING) ? COLOR_CYAN : COLOR_BLUE;
                eyeColor = accent;
                rimColor = accent;
            } else if (mState == STATE_DONE) {
                accent = COLOR_GREEN;
                eyeColor = COLOR_GREEN;
                rimColor = COLOR_GREEN;
            } else if (mState == STATE_ERROR) {
                accent = COLOR_RED;
                eyeColor = COLOR_RED;
                rimColor = COLOR_RED;
            } else {
                accent = COLOR_GREEN;
                eyeColor = (mExpression == EXPR_SLEEPY) ? Color.parseColor("#99A7F3D0") : COLOR_MINT_EYE;
                rimColor = Color.parseColor("#55FFFFFF");
            }

            int glowSoft = Color.argb(44, Color.red(accent), Color.green(accent), Color.blue(accent));
            int glowMid = Color.argb(90, Color.red(accent), Color.green(accent), Color.blue(accent));

            // Soft floating drop shadow directly under robot head
            float shadowScale = 1f - mHopY * 0.04f;
            canvas.drawOval(
                cx - dpf(17f) * shadowScale,
                baseHeadCy + headH / 2f + dpf(2.2f),
                cx + dpf(17f) * shadowScale,
                baseHeadCy + headH / 2f + dpf(6.5f),
                mShadowPaint
            );

            canvas.save();
            canvas.translate(dpf(mShakeX), 0f);
            canvas.rotate(mTiltDeg, cx, cy);

            // 1. Springy Antenna + Glowing Signal Tip Bulb
            float antBaseX = cx;
            float antBaseY = cy - headH / 2f + dpf(1f);
            float antBendPx = dpf(mAntennaBend) + (float) Math.sin(mBreath * Math.PI) * dpf(0.8f);
            float antTipX = antBaseX + antBendPx;
            float antTipY = antBaseY - dpf(9.5f);

            mAntennaPaint.setStrokeWidth(dpf(2.6f));
            mPath.reset();
            mPath.moveTo(antBaseX, antBaseY);
            mPath.quadTo(antBaseX + antBendPx * 0.25f, antBaseY - dpf(5.5f), antTipX, antTipY);
            canvas.drawPath(mPath, mAntennaPaint);

            // Antenna mount cap
            mEarPaint.setColor(Color.parseColor("#FF384152"));
            canvas.drawRoundRect(
                antBaseX - dpf(4.8f), antBaseY - dpf(2.4f),
                antBaseX + dpf(4.8f), antBaseY + dpf(2f),
                dpf(2f), dpf(2f), mEarPaint
            );

            // Glowing LED tip bulb (pulses brighter while running/thinking)
            float bulbR = dpf(3.2f + (mState == STATE_RUNNING ? mBreath * 0.6f : 0f));
            mBulbPaint.setColor(glowSoft);
            canvas.drawCircle(antTipX, antTipY, bulbR + dpf(4.0f), mBulbPaint);
            mBulbPaint.setColor(glowMid);
            canvas.drawCircle(antTipX, antTipY, bulbR + dpf(1.7f), mBulbPaint);
            mBulbPaint.setColor(accent);
            canvas.drawCircle(antTipX, antTipY, bulbR, mBulbPaint);
            // Tiny glass highlight on bulb
            canvas.drawCircle(antTipX - dpf(1f), antTipY - dpf(1f), dpf(0.95f), mSparklePaint);

            // 2. Cute Side Ear Pods / Audio Caps
            float earW = dpf(4.6f);
            float earH = dpf(14.5f);
            mEarPaint.setColor(Color.parseColor("#FF252C3B"));
            // Left ear
            mEarRect.set(cx - headW / 2f - earW + dpf(1.5f), cy - earH / 2f,
                cx - headW / 2f + dpf(1.5f), cy + earH / 2f);
            canvas.drawRoundRect(mEarRect, dpf(2.3f), dpf(2.3f), mEarPaint);
            // Right ear
            mEarRect.set(cx + headW / 2f - dpf(1.5f), cy - earH / 2f,
                cx + headW / 2f + earW - dpf(1.5f), cy + earH / 2f);
            canvas.drawRoundRect(mEarRect, dpf(2.3f), dpf(2.3f), mEarPaint);

            // Tiny LED accent strips on both ear pods
            mBulbPaint.setColor(accent);
            canvas.drawRoundRect(
                cx - headW / 2f - dpf(1.6f), cy - dpf(3.5f),
                cx - headW / 2f - dpf(0.4f), cy + dpf(3.5f),
                dpf(0.6f), dpf(0.6f), mBulbPaint);
            canvas.drawRoundRect(
                cx + headW / 2f + dpf(0.4f), cy - dpf(3.5f),
                cx + headW / 2f + dpf(1.6f), cy + dpf(3.5f),
                dpf(0.6f), dpf(0.6f), mBulbPaint);

            // 3. Outer Soft State Glow Halo + Metallic Obsidian Head Shell
            mHeadRect.set(cx - headW / 2f, cy - headH / 2f, cx + headW / 2f, cy + headH / 2f);
            if (mState != STATE_IDLE) {
                mGlowPaint.setColor(glowSoft);
                mGlowPaint.setStrokeWidth(dpf(6.5f));
                canvas.drawRoundRect(mHeadRect, headR, headR, mGlowPaint);
            }
            canvas.drawRoundRect(mHeadRect, headR, headR, mHeadPaint);

            // Crisp metallic bevel rim stroke
            mHeadRimPaint.setColor(mState == STATE_IDLE ? Color.parseColor("#44FFFFFF") : rimColor);
            mHeadRimPaint.setStrokeWidth(dpf(mState == STATE_IDLE ? 1.1f : 1.7f));
            canvas.drawRoundRect(mHeadRect, headR, headR, mHeadRimPaint);

            // Subtle top-edge highlight reflection on helmet shell
            mHeadRimPaint.setColor(Color.parseColor("#2AFFFFFF"));
            mHeadRimPaint.setStrokeWidth(dpf(0.9f));
            canvas.drawLine(cx - dpf(12f), cy - headH / 2f + dpf(1.8f),
                cx + dpf(12f), cy - headH / 2f + dpf(1.8f), mHeadRimPaint);

            // 4. Deep Glossy OLED Visor Face Screen
            float visorW = dpf(37f);
            float visorH = dpf(24.5f);
            float visorR = dpf(9.5f);
            mVisorRect.set(cx - visorW / 2f, cy - visorH / 2f + dpf(0.5f),
                cx + visorW / 2f, cy + visorH / 2f + dpf(0.5f));
            canvas.drawRoundRect(mVisorRect, visorR, visorR, mVisorPaint);

            // Subtle glass diagonal sheen across visor corner
            canvas.save();
            mPath.reset();
            mPath.addRoundRect(mVisorRect, visorR, visorR, Path.Direction.CW);
            canvas.clipPath(mPath);
            mSheenPath.reset();
            mSheenPath.moveTo(mVisorRect.left - dpf(2f), mVisorRect.top + dpf(11f));
            mSheenPath.lineTo(mVisorRect.left + dpf(13f), mVisorRect.top - dpf(2f));
            mSheenPath.lineTo(mVisorRect.left + dpf(20f), mVisorRect.top - dpf(2f));
            mSheenPath.lineTo(mVisorRect.left + dpf(2f), mVisorRect.top + dpf(15f));
            mSheenPath.close();
            canvas.drawPath(mSheenPath, mSheenPaint);
            canvas.restore();

            // 5. Expressive Animated Face (Eyes + Catchlights + Cheeks + Live Mouth)
            float faceX = cx + dpf(mLookX);
            float faceY = cy - dpf(1.2f) + dpf(mLookY);
            float eyeGap = dpf(7.6f);
            float leftCx = faceX - eyeGap;
            float rightCx = faceX + eyeGap;

            mEyePaint.setColor(eyeColor);
            mEyeGlowPaint.setColor(Color.argb(66, Color.red(eyeColor), Color.green(eyeColor), Color.blue(eyeColor)));
            mMouthPaint.setColor(eyeColor);

            // Soft rosy cheek blush on happy/done or cute wink!
            if (mExpression == EXPR_HAPPY || mExpression == EXPR_WINK) {
                mBlushPaint.setColor(mExpression == EXPR_HAPPY ? Color.parseColor("#554ADE80") : COLOR_BLUSH_HAPPY);
                canvas.drawOval(leftCx - dpf(5.2f), faceY + dpf(4.4f), leftCx + dpf(1.0f), faceY + dpf(7.2f), mBlushPaint);
                canvas.drawOval(rightCx - dpf(1.0f), faceY + dpf(4.4f), rightCx + dpf(5.2f), faceY + dpf(7.2f), mBlushPaint);
            }

            // EYES
            if (mExpression == EXPR_HAPPY) {
                // Big joyful curved "^  ^" robot smile eyes
                mMouthPaint.setStrokeWidth(dpf(2.5f));
                drawHappyArcEye(canvas, leftCx, faceY);
                drawHappyArcEye(canvas, rightCx, faceY);

            } else if (mExpression == EXPR_WINK) {
                // Adorable playful wink: left eye open with sparkle, right eye happy "^"
                drawExpressivePillEye(canvas, leftCx, faceY, dpf(6.2f), dpf(7.8f), true);
                mMouthPaint.setStrokeWidth(dpf(2.4f));
                drawHappyArcEye(canvas, rightCx, faceY);

            } else if (mExpression == EXPR_ERROR) {
                // Sharp slanted alert robot eyes
                mMouthPaint.setStrokeWidth(dpf(2.5f));
                canvas.drawLine(leftCx - dpf(3.5f), faceY - dpf(2.2f), leftCx + dpf(3.2f), faceY + dpf(1.6f), mMouthPaint);
                canvas.drawLine(rightCx + dpf(3.5f), faceY - dpf(2.2f), rightCx - dpf(3.2f), faceY + dpf(1.6f), mMouthPaint);

            } else if (mExpression == EXPR_SURPRISED) {
                // Wide round shock eyes with crisp catchlights!
                float r = dpf(4.1f);
                canvas.drawCircle(leftCx, faceY, r + dpf(1.8f), mEyeGlowPaint);
                canvas.drawCircle(rightCx, faceY, r + dpf(1.8f), mEyeGlowPaint);
                canvas.drawCircle(leftCx, faceY, r, mEyePaint);
                canvas.drawCircle(rightCx, faceY, r, mEyePaint);
                canvas.drawCircle(leftCx - dpf(1.2f), faceY - dpf(1.2f), dpf(1.2f), mSparklePaint);
                canvas.drawCircle(rightCx - dpf(1.2f), faceY - dpf(1.2f), dpf(1.2f), mSparklePaint);

            } else if (mExpression == EXPR_SLEEPY) {
                // Cozy half-closed sleepy eyes
                mMouthPaint.setStrokeWidth(dpf(2.1f));
                canvas.drawLine(leftCx - dpf(3.2f), faceY + dpf(1.0f), leftCx + dpf(3.2f), faceY + dpf(1.0f), mMouthPaint);
                canvas.drawLine(rightCx - dpf(3.2f), faceY + dpf(1.0f), rightCx + dpf(3.2f), faceY + dpf(1.0f), mMouthPaint);

            } else if (mExpression == EXPR_THINKING) {
                // Asymmetric curious thinking eyes tilted upward
                float lH = Math.max(dpf(1.5f), dpf(5.8f) * mBlinkScale);
                float rH = Math.max(dpf(1.5f), dpf(8.0f) * mBlinkScale);
                drawExpressivePillEye(canvas, leftCx, faceY - dpf(0.6f), dpf(5.8f), lH, mBlinkScale > 0.55f);
                drawExpressivePillEye(canvas, rightCx, faceY - dpf(1.4f), dpf(6.2f), rH, mBlinkScale > 0.55f);

            } else if (mExpression == EXPR_FOCUSED) {
                // Sleek intense glowing visor eyes
                float eh = Math.max(dpf(1.5f), dpf(5.8f) * mBlinkScale);
                drawExpressivePillEye(canvas, leftCx, faceY, dpf(7.2f), eh, mBlinkScale > 0.55f);
                drawExpressivePillEye(canvas, rightCx, faceY, dpf(7.2f), eh, mBlinkScale > 0.55f);

            } else {
                // Normal / Scanning: big adorable LED pill eyes with sparkling catchlight
                float eh = Math.max(dpf(1.5f), dpf(8.0f) * mBlinkScale);
                drawExpressivePillEye(canvas, leftCx, faceY, dpf(6.2f), eh, mBlinkScale > 0.55f);
                drawExpressivePillEye(canvas, rightCx, faceY, dpf(6.2f), eh, mBlinkScale > 0.55f);
            }

            // LIVE ANIMATED MOUTH
            float mouthY = cy + dpf(7.4f);
            if (mExpression == EXPR_HAPPY) {
                // Big joyful curved grin!
                mMouthPaint.setStrokeWidth(dpf(1.9f));
                mPath.reset();
                mPath.moveTo(cx - dpf(6.2f), mouthY - dpf(1.2f));
                mPath.quadTo(cx, mouthY + dpf(4.8f), cx + dpf(6.2f), mouthY - dpf(1.2f));
                canvas.drawPath(mPath, mMouthPaint);

            } else if (mExpression == EXPR_SURPRISED) {
                // Cute little shocked "O" mouth
                mMouthPaint.setStrokeWidth(dpf(1.8f));
                canvas.drawCircle(cx, mouthY + dpf(0.5f), dpf(2.5f), mMouthPaint);

            } else if (mExpression == EXPR_ERROR) {
                // Zigzag worried/oops mouth
                mMouthPaint.setStrokeWidth(dpf(1.8f));
                mPath.reset();
                mPath.moveTo(cx - dpf(6.5f), mouthY + dpf(1.2f));
                mPath.lineTo(cx - dpf(3.2f), mouthY - dpf(1.6f));
                mPath.lineTo(cx, mouthY + dpf(1.2f));
                mPath.lineTo(cx + dpf(3.2f), mouthY - dpf(1.6f));
                mPath.lineTo(cx + dpf(6.5f), mouthY + dpf(1.2f));
                canvas.drawPath(mPath, mMouthPaint);

            } else if (mState == STATE_RUNNING && mExpression == EXPR_FOCUSED) {
                // Animated 3-bar talking/coding LED equalizer mouth!
                for (int i = -1; i <= 1; i++) {
                    float bx = cx + i * dpf(4.2f);
                    float wave = (float) Math.abs(Math.sin(mTalkPhase + i * 1.15f));
                    float bh = dpf(1.8f + wave * 3.2f);
                    mBarRect.set(bx - dpf(1.2f), mouthY - bh / 2f, bx + dpf(1.2f), mouthY + bh / 2f);
                    canvas.drawRoundRect(mBarRect, dpf(1.2f), dpf(1.2f), mEyePaint);
                }

            } else if (mExpression == EXPR_SCANNING) {
                // Sleek flat radar pulse line
                mMouthPaint.setStrokeWidth(dpf(1.5f));
                float pulseW = dpf(4.0f + (float) Math.abs(Math.sin(mTalkPhase)) * 3.6f);
                canvas.drawLine(cx - pulseW, mouthY, cx + pulseW, mouthY, mMouthPaint);

            } else if (mExpression == EXPR_THINKING) {
                // Cute puzzled sideways thinking mouth
                mMouthPaint.setStrokeWidth(dpf(1.6f));
                mPath.reset();
                mPath.moveTo(cx - dpf(3.6f), mouthY + dpf(0.6f));
                mPath.quadTo(cx, mouthY - dpf(0.8f), cx + dpf(3.6f), mouthY - dpf(0.2f));
                canvas.drawPath(mPath, mMouthPaint);

            } else if (mExpression == EXPR_SLEEPY) {
                // Tiny peaceful breathing dot mouth
                canvas.drawCircle(cx, mouthY + dpf(0.2f), dpf(1.3f + mBreath * 0.6f), mEyePaint);

            } else if (mExpression == EXPR_WINK) {
                // Cheeky smirk!
                mMouthPaint.setStrokeWidth(dpf(1.7f));
                mPath.reset();
                mPath.moveTo(cx - dpf(3.8f), mouthY + dpf(0.2f));
                mPath.quadTo(cx + dpf(1.2f), mouthY + dpf(2.8f), cx + dpf(5.0f), mouthY - dpf(1.2f));
                canvas.drawPath(mPath, mMouthPaint);

            } else {
                // Friendly gentle idle smile
                mMouthPaint.setStrokeWidth(dpf(1.6f));
                mPath.reset();
                mPath.moveTo(cx - dpf(4.0f), mouthY - dpf(0.3f));
                mPath.quadTo(cx, mouthY + dpf(2.5f), cx + dpf(4.0f), mouthY - dpf(0.3f));
                canvas.drawPath(mPath, mMouthPaint);
            }

            canvas.restore();
        }

        private void drawExpressivePillEye(Canvas canvas, float ex, float ey, float w, float h, boolean sparkle) {
            float glowPad = dpf(1.8f);
            mEyeRect.set(ex - w / 2f - glowPad, ey - h / 2f - glowPad,
                ex + w / 2f + glowPad, ey + h / 2f + glowPad);
            canvas.drawRoundRect(mEyeRect, (w + glowPad * 2) / 2f, (w + glowPad * 2) / 2f, mEyeGlowPaint);

            mEyeRect.set(ex - w / 2f, ey - h / 2f, ex + w / 2f, ey + h / 2f);
            canvas.drawRoundRect(mEyeRect, w / 2f, w / 2f, mEyePaint);

            if (sparkle) {
                canvas.drawCircle(ex - w * 0.16f, ey - h * 0.22f, dpf(1.05f), mSparklePaint);
            }
        }

        private void drawHappyArcEye(Canvas canvas, float ex, float ey) {
            mPath.reset();
            mPath.moveTo(ex - dpf(3.5f), ey + dpf(1.6f));
            mPath.quadTo(ex, ey - dpf(3.8f), ex + dpf(3.5f), ey + dpf(1.6f));
            canvas.drawPath(mPath, mMouthPaint);
        }
    }

    // ==================== Organic Robot Life & Playful Reactions ====================

    private void startOrganicLife() {
        if (mBreathAnimator == null) {
            mBreathAnimator = ValueAnimator.ofFloat(0f, 1f);
            mBreathAnimator.setDuration(2200);
            mBreathAnimator.setRepeatMode(ValueAnimator.REVERSE);
            mBreathAnimator.setRepeatCount(ValueAnimator.INFINITE);
            mBreathAnimator.addUpdateListener(a -> {
                if (mRobotView != null) mRobotView.setBreath((float) a.getAnimatedValue());
            });
            mBreathAnimator.start();
        }
        mMainHandler.removeCallbacks(mBlinkLoopRunnable);
        mMainHandler.removeCallbacks(mIdleGlanceRunnable);
        mMainHandler.postDelayed(mBlinkLoopRunnable, 1500);
        mMainHandler.postDelayed(mIdleGlanceRunnable, 2800);
        resetSleepTimer();
    }

    private void resetSleepTimer() {
        mMainHandler.removeCallbacks(mGoSleepyRunnable);
        if (mState == STATE_IDLE) {
            mMainHandler.postDelayed(mGoSleepyRunnable, SLEEPY_AFTER_IDLE_MS);
        }
    }

    private void enterSleepyMode() {
        if (mState == STATE_IDLE && !mDragging && !mPhysicsRunning) {
            mExpression = EXPR_SLEEPY;
            animateLook(0f, 0.5f, 350);
            if (mRobotView != null) mRobotView.invalidate();
        }
    }

    private void wakeIfSleepy() {
        if (mExpression == EXPR_SLEEPY) {
            mExpression = EXPR_NORMAL;
            animateLook(0f, 0f, 180);
            if (mRobotView != null) mRobotView.invalidate();
        }
        resetSleepTimer();
    }

    private void performNaturalLife() {
        if (mRobotView == null) return;
        if (mExpression == EXPR_NORMAL || mExpression == EXPR_FOCUSED || mExpression == EXPR_THINKING) {
            int roll = mRandom.nextInt(10);
            if (mState == STATE_IDLE && roll == 0 && !mDragging && !mPhysicsRunning) {
                // Occasional adorable playful wink!
                triggerTempExpr(EXPR_WINK, 900);
            } else if (roll == 1 || roll == 2) {
                // Cute double-blink
                triggerBlink(true);
            } else {
                triggerBlink(false);
            }
        }
        long nextDelay = 2500L + mRandom.nextInt(3200);
        mMainHandler.postDelayed(mBlinkLoopRunnable, nextDelay);
    }

    private void triggerBlink(boolean doubleBlink) {
        if (mBlinkAnimator != null) mBlinkAnimator.cancel();
        mBlinkAnimator = doubleBlink
            ? ValueAnimator.ofFloat(1f, 0.1f, 1f, 0.1f, 1f)
            : ValueAnimator.ofFloat(1f, 0.1f, 1f);
        mBlinkAnimator.setDuration(doubleBlink ? 320 : 165);
        mBlinkAnimator.addUpdateListener(a -> {
            if (mRobotView != null) mRobotView.setBlinkScale((float) a.getAnimatedValue());
        });
        mBlinkAnimator.start();
    }

    private void performIdleGlance() {
        if (mRobotView == null) return;
        if (mState == STATE_IDLE && mExpression == EXPR_NORMAL && !mDragging && !mPhysicsRunning) {
            float targetX = (mRandom.nextInt(3) - 1) * 2.4f;
            float targetY = mRandom.nextBoolean() ? 0f : -1.0f;
            animateLook(targetX, targetY, 260);
        }
        long nextDelay = 3000L + mRandom.nextInt(3500);
        mMainHandler.postDelayed(mIdleGlanceRunnable, nextDelay);
    }

    private void animateLook(float targetX, float targetY, long durationMs) {
        if (mRobotView == null) return;
        if (mGlanceAnimator != null) mGlanceAnimator.cancel();
        float startX = mRobotView.mLookX;
        float startY = mRobotView.mLookY;
        mGlanceAnimator = ValueAnimator.ofFloat(0f, 1f);
        mGlanceAnimator.setDuration(durationMs);
        mGlanceAnimator.setInterpolator(new DecelerateInterpolator());
        mGlanceAnimator.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            if (mRobotView != null) {
                mRobotView.setLookX(startX + (targetX - startX) * f);
                mRobotView.setLookY(startY + (targetY - startY) * f);
            }
        });
        mGlanceAnimator.start();
    }

    private void startTalkAnim() {
        if (mTalkAnimator == null) {
            mTalkAnimator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2.0));
            mTalkAnimator.setDuration(680);
            mTalkAnimator.setRepeatCount(ValueAnimator.INFINITE);
            mTalkAnimator.setInterpolator(new LinearInterpolator());
            mTalkAnimator.addUpdateListener(a -> {
                if (mRobotView != null) mRobotView.setTalkPhase((float) a.getAnimatedValue());
            });
        }
        if (!mTalkAnimator.isRunning()) mTalkAnimator.start();
    }

    private void stopTalkAnim() {
        if (mTalkAnimator != null && mTalkAnimator.isRunning()) mTalkAnimator.cancel();
        stopScanAnim();
    }

    private void startScanAnim() {
        if (mScanAnimator != null && mScanAnimator.isRunning()) return;
        mScanAnimator = ValueAnimator.ofFloat(-3.0f, 3.0f);
        mScanAnimator.setDuration(820);
        mScanAnimator.setRepeatMode(ValueAnimator.REVERSE);
        mScanAnimator.setRepeatCount(ValueAnimator.INFINITE);
        mScanAnimator.addUpdateListener(a -> {
            if (mRobotView != null && mExpression == EXPR_SCANNING) {
                mRobotView.setLookX((float) a.getAnimatedValue());
                mRobotView.setLookY(0f);
            }
        });
        mScanAnimator.start();
    }

    private void stopScanAnim() {
        if (mScanAnimator != null && mScanAnimator.isRunning()) mScanAnimator.cancel();
    }

    private void triggerHappyHop() {
        if (mBounceAnimator != null) mBounceAnimator.cancel();
        mBounceAnimator = ValueAnimator.ofFloat(0f, 5.5f, 0f, 2.4f, 0f);
        mBounceAnimator.setDuration(520);
        mBounceAnimator.setInterpolator(new DecelerateInterpolator());
        mBounceAnimator.addUpdateListener(a -> {
            if (mRobotView != null) mRobotView.setHopY((float) a.getAnimatedValue());
        });
        mBounceAnimator.start();
    }

    private void triggerErrorShake() {
        if (mShakeAnimator != null) mShakeAnimator.cancel();
        mShakeAnimator = ValueAnimator.ofFloat(0f, -3.5f, 3.5f, -2.5f, 2.5f, -1f, 0f);
        mShakeAnimator.setDuration(380);
        mShakeAnimator.addUpdateListener(a -> {
            if (mRobotView != null) mRobotView.setShakeX((float) a.getAnimatedValue());
        });
        mShakeAnimator.start();
    }

    private void triggerTempExpr(int tempExpr, long durationMs) {
        if (mExpression == EXPR_ERROR || mExpression == EXPR_HAPPY) return;
        if (mExpression != tempExpr) {
            mSavedExpression = mExpression;
        }
        mExpression = tempExpr;
        if (mRobotView != null) mRobotView.invalidate();
        mMainHandler.removeCallbacks(mClearTempExprRunnable);
        mMainHandler.postDelayed(mClearTempExprRunnable, durationMs);
    }

    private void restoreFromTempExpr() {
        if (mExpression == EXPR_SURPRISED || mExpression == EXPR_WINK) {
            mExpression = (mState == STATE_IDLE) ? EXPR_NORMAL : mSavedExpression;
            animateLook(0f, 0f, 200);
            if (mRobotView != null) mRobotView.invalidate();
        }
    }

    // ==================== 60/120 FPS Carrom Physics + Dynamic Tilt ====================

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
        if (!mPhysicsRunning || mRobotView == null || mWindowManager == null) {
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

        float damping = (float) Math.pow(0.085, dt);
        mVelX *= damping;
        mVelY *= damping;

        mPosX += mVelX * dt;
        mPosY += mVelY * dt;

        // Playful dynamic banking head-tilt & antenna inertia bend!
        mRobotView.setTiltDeg(clamp(mVelX * 0.008f, -13f, 13f));
        mRobotView.setAntennaBend(clamp(-mVelX * 0.0038f, -6.5f, 6.5f));

        float minX = -dp(6);
        float maxX = mScreenW - mWindowSizePx + dp(6);
        boolean bounced = false;
        float bounceDirX = 0f;
        final float restitution = 0.62f;

        if (mPosX < minX) {
            mPosX = minX;
            mVelX = Math.abs(mVelX) * restitution;
            bounced = true;
            bounceDirX = 1f;
        } else if (mPosX > maxX) {
            mPosX = maxX;
            mVelX = -Math.abs(mVelX) * restitution;
            bounced = true;
            bounceDirX = -1f;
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

        if (bounced && Math.hypot(mVelX, mVelY) > 250f) {
            triggerTempExpr(EXPR_SURPRISED, 460);
            animateLook(clamp(bounceDirX * 2.0f, -2.5f, 2.5f), -0.5f, 120);
            try {
                mRobotView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } catch (Exception ignored) {}
        }

        mParams.x = Math.round(mPosX);
        mParams.y = Math.round(mPosY);
        try {
            mWindowManager.updateViewLayout(mRobotView, mParams);
        } catch (Exception ignored) {
            stopPhysics();
            return;
        }

        if (Math.hypot(mVelX, mVelY) > 45f) {
            Choreographer.getInstance().postFrameCallback(this);
        } else {
            mPhysicsRunning = false;
            mRobotView.setTiltDeg(0f);
            mRobotView.setAntennaBend(0f);
        }
    }

    private float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    // ==================== agy-Smart Live Mood Detection (Zero Text Output) ====================

    private void scheduleStatusParse() {
        mMainHandler.removeCallbacks(mParseRunnable);
        mMainHandler.postDelayed(mParseRunnable, 220);
        mMainHandler.removeCallbacks(mIdleDoneRunnable);
        mMainHandler.postDelayed(mIdleDoneRunnable, mInTuiSession ? IDLE_DONE_TUI_MS : IDLE_DONE_NORMAL_MS);
    }

    private void parseAndUpdateStatus() {
        TerminalSession session = sTargetSession;
        if (session == null || mRobotView == null) return;
        TerminalEmulator emu = session.getEmulator();
        if (emu == null) return;
        TerminalBuffer screen = emu.getScreen();
        if (screen == null) return;

        String raw;
        try {
            int rows = emu.mRows;
            int cols = emu.mColumns;
            if (rows <= 0 || cols <= 0) return;
            raw = screen.getSelectedText(0, Math.max(0, rows - 26), Math.max(0, cols - 1), rows - 1, false);
        } catch (Exception ignored) {
            return;
        }

        if (raw == null || raw.trim().isEmpty()) return;

        mInTuiSession = isTuiScreen(raw.toLowerCase(Locale.US));

        String[] lines = raw.split("\\r?\\n");
        String fallbackLine = "";
        String activityLine = "";
        boolean isPromptAtBottom = false;
        boolean sawNonChromeBottom = false;

        for (int i = lines.length - 1; i >= 0; i--) {
            String cleaned = cleanTerminalLine(lines[i]);
            if (cleaned.isEmpty()) continue;

            if (!sawNonChromeBottom && isShellPrompt(cleaned)) {
                isPromptAtBottom = true;
                sawNonChromeBottom = true;
                continue;
            }
            if (isShellPrompt(cleaned)) continue;
            if (isTuiChromeLine(cleaned)) continue;

            sawNonChromeBottom = true;
            if (fallbackLine.isEmpty()) fallbackLine = cleaned;
            if (isHighSignalActivity(cleaned)) {
                activityLine = cleaned;
                break;
            }
            if (!fallbackLine.isEmpty() && lines.length - i > 8) break;
        }

        String bestLine = !activityLine.isEmpty() ? activityLine : fallbackLine;
        if (bestLine.isEmpty()) return;

        boolean looksError = isRealErrorLine(bestLine);
        boolean looksDone = isExplicitDoneLine(bestLine);

        if (looksError) {
            boolean newlyErrored = (mState != STATE_ERROR);
            mWasActive = false;
            mLastMeaningfulLine = bestLine;
            applyState(STATE_ERROR, EXPR_ERROR, newlyErrored);
            mMainHandler.removeCallbacks(mHideToIdleRunnable);
            mMainHandler.postDelayed(mHideToIdleRunnable, 4800);
        } else if ((isPromptAtBottom && mWasActive) || (looksDone && mInTuiSession && mWasActive)) {
            mWasActive = false;
            applyState(STATE_DONE, EXPR_HAPPY, true);
            mMainHandler.removeCallbacks(mHideToIdleRunnable);
            mMainHandler.postDelayed(mHideToIdleRunnable, 3800);
        } else if (!isPromptAtBottom) {
            mWasActive = true;
            mLastMeaningfulLine = bestLine;
            applyState(STATE_RUNNING, pickRobotExpression(bestLine), false);
            mMainHandler.removeCallbacks(mHideToIdleRunnable);

            mMainHandler.removeCallbacks(mIdleDoneRunnable);
            mMainHandler.postDelayed(mIdleDoneRunnable, mInTuiSession ? IDLE_DONE_TUI_MS : IDLE_DONE_NORMAL_MS);
        }
    }

    private void markDoneIfQuiet() {
        if (!mWasActive) return;
        mWasActive = false;
        applyState(STATE_DONE, EXPR_HAPPY, true);
        mMainHandler.removeCallbacks(mHideToIdleRunnable);
        mMainHandler.postDelayed(mHideToIdleRunnable, 3600);
    }

    private int pickRobotExpression(String line) {
        String l = line.toLowerCase(Locale.US);
        if (l.contains("reading") || l.contains("searching") || l.contains("grep") ||
            l.contains("scanning") || l.contains("checking") || l.contains("inspect")) {
            return EXPR_SCANNING;
        }
        if (l.contains("thinking") || l.contains("analyzing") || l.contains("planning") ||
            l.contains("reasoning")) {
            return EXPR_THINKING;
        }
        return EXPR_FOCUSED;
    }

    private boolean isTuiScreen(String rawLower) {
        return rawLower.contains("esc to cancel") ||
            rawLower.contains("shift+tab") ||
            rawLower.contains("? for shortcuts") ||
            rawLower.contains("accept edits") ||
            rawLower.contains("type a message") ||
            rawLower.contains("ask anything") ||
            rawLower.contains("antigravity") ||
            rawLower.contains("thinking") ||
            rawLower.contains("context left");
    }

    private boolean isTuiChromeLine(String line) {
        String lower = line.toLowerCase(Locale.US);
        if (lower.equals("?") || lower.length() < 2) return true;
        if (TOKEN_COUNTER_PATTERN.matcher(lower).matches()) return true;
        return lower.contains("type a message") ||
            lower.contains("ask anything") ||
            lower.contains("send a message") ||
            lower.contains("shift+tab") ||
            lower.contains("? for shortcuts") ||
            lower.contains("ctrl+c to exit") ||
            lower.contains("ctrl+d to exit") ||
            lower.contains("esc to cancel") ||
            lower.contains("esc to interrupt") ||
            lower.contains("press enter to") ||
            lower.contains("auto-accept") ||
            lower.contains("accept edits") ||
            lower.contains("context left") ||
            lower.contains("bypass permissions") ||
            lower.startsWith("model:") ||
            lower.startsWith("tokens:") ||
            lower.equals("accept") ||
            lower.equals("reject") ||
            lower.equals("cancel");
    }

    private boolean isHighSignalActivity(String line) {
        String l = line.toLowerCase(Locale.US);
        return l.contains("thinking") || l.contains("analyzing") || l.contains("planning") ||
            l.contains("running") || l.contains("editing") || l.contains("writing") ||
            l.contains("creating") || l.contains("updating") || l.contains("reading") ||
            l.contains("searching") || l.contains("building") || l.contains("compiling") ||
            l.contains("testing") || l.contains("verifying") || l.contains("installing") ||
            l.contains("downloading") || l.contains("fetching") || l.contains("pushing") ||
            l.contains("deploying") || l.contains("committing") || l.contains("fixing") ||
            l.contains("error:") || l.contains("failed") || l.contains("completed") ||
            l.contains("success");
    }

    private boolean isRealErrorLine(String line) {
        String l = line.toLowerCase(Locale.US);
        if (l.contains("0 error") || l.contains("no error") || l.contains("errors: 0") ||
            l.contains("error-free") || l.contains("0 failed")) {
            return false;
        }
        return l.contains("error:") || l.contains("fatal:") || l.contains("failed") ||
            l.contains("exception") || l.contains("permission denied") ||
            l.contains("context deadline exceeded") || l.contains("command not found") ||
            l.contains("traceback");
    }

    private boolean isExplicitDoneLine(String line) {
        String l = line.toLowerCase(Locale.US);
        return l.contains("build successful") || l.contains("completed with 'success'") ||
            l.contains("done in ") || l.contains("all done") || l.contains("task complete");
    }

    private String cleanTerminalLine(String input) {
        if (input == null) return "";
        String s = ANSI_PATTERN.matcher(input).replaceAll("");
        s = JUNK_CHARS_PATTERN.matcher(s).replaceAll(" ");
        s = s.replace('\t', ' ').replaceAll("\\s{2,}", " ").trim();
        s = LEADING_BULLET_PATTERN.matcher(s).replaceAll("").trim();
        if (s.length() < 2) return "";
        if (s.replaceAll("[-=_*#~.|:;>+\\s()\\[\\]{}]+", "").isEmpty()) return "";
        return s;
    }

    private boolean isShellPrompt(String line) {
        return line.equals("$") || line.equals("#") || line.endsWith(" $") ||
            line.endsWith(" #") || line.equals("~ $") || line.equals("~ #") ||
            line.matches("^\\S+\\s*[\\$#]$");
    }

    private void applyState(int newState, int newExpr, boolean hapticFeedback) {
        mMainHandler.removeCallbacks(mGoSleepyRunnable);
        mState = newState;
        mExpression = newExpr;
        mSavedExpression = newExpr;

        if (newState == STATE_RUNNING) {
            startTalkAnim();
            if (newExpr == EXPR_SCANNING) {
                startScanAnim();
            } else {
                stopScanAnim();
                if (newExpr == EXPR_THINKING) {
                    animateLook(mRandom.nextBoolean() ? -1.8f : 1.8f, -1.2f, 240);
                } else {
                    animateLook(0f, 0f, 180);
                }
            }
        } else {
            stopTalkAnim();
            animateLook(0f, 0f, 180);
            if (newState == STATE_DONE && hapticFeedback) {
                triggerHappyHop();
            } else if (newState == STATE_ERROR && hapticFeedback) {
                triggerErrorShake();
            }
            if (mRobotView != null) mRobotView.invalidate();
        }

        if (hapticFeedback && mRobotView != null) {
            try {
                mRobotView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (newState == STATE_ERROR) {
                    mMainHandler.postDelayed(() -> {
                        if (mRobotView != null) {
                            try {
                                mRobotView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            } catch (Exception ignored) {}
                        }
                    }, 110);
                }
            } catch (Exception ignored) {}
        }
    }

    private void resetToIdle() {
        mState = STATE_IDLE;
        mExpression = EXPR_NORMAL;
        mSavedExpression = EXPR_NORMAL;
        stopTalkAnim();
        animateLook(0f, 0f, 240);
        if (mRobotView != null) mRobotView.invalidate();
        resetSleepTimer();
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
        Intent i = new Intent(this, TermuxActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(i);
    }

    private final class CarromTouchListener implements View.OnTouchListener {
        private VelocityTracker mVelocityTracker;
        private float mStartRawX, mStartRawY;
        private float mStartPosX, mStartPosY;
        private float mLastRawX;
        private long mDownTime;
        private boolean mMoved;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    stopPhysics();
                    wakeIfSleepy();
                    mDragging = true;
                    mMoved = false;
                    mDownTime = System.currentTimeMillis();
                    mStartRawX = e.getRawX();
                    mStartRawY = e.getRawY();
                    mLastRawX = mStartRawX;
                    mStartPosX = mPosX;
                    mStartPosY = mPosY;
                    if (mVelocityTracker != null) mVelocityTracker.recycle();
                    mVelocityTracker = VelocityTracker.obtain();
                    mVelocityTracker.addMovement(e);

                    mRobotView.animate().scaleX(0.91f).scaleY(0.91f).setDuration(90).start();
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
                    float stepX = e.getRawX() - mLastRawX;
                    mLastRawX = e.getRawX();
                    if (Math.hypot(dx, dy) > dp(8)) mMoved = true;

                    // Playful eye tracking + live head tilt + springy antenna sway!
                    if (mMoved && mRobotView != null) {
                        mRobotView.setTiltDeg(clamp(stepX * 0.45f, -12f, 12f));
                        mRobotView.setAntennaBend(clamp(-stepX * 0.25f, -6.5f, 6.5f));
                        if (mExpression != EXPR_HAPPY && mExpression != EXPR_ERROR) {
                            mRobotView.setLookX(clamp(dx * 0.03f, -2.6f, 2.6f));
                            mRobotView.setLookY(clamp(dy * 0.02f, -1.8f, 1.8f));
                        }
                    }

                    mPosX = mStartPosX + dx;
                    mPosY = clamp(mStartPosY + dy, mMinY - dp(12), mScreenH - mWindowSizePx);
                    mParams.x = Math.round(mPosX);
                    mParams.y = Math.round(mPosY);
                    try {
                        mWindowManager.updateViewLayout(mRobotView, mParams);
                    } catch (Exception ignored) {}

                    float centerX = mPosX + mWindowSizePx / 2f;
                    float centerY = mPosY + mWindowSizePx / 2f;
                    float dismissX = mScreenW / 2f;
                    float dismissY = mScreenH - dp(71);
                    boolean nowOver = Math.hypot(centerX - dismissX, centerY - dismissY) < dp(64);
                    if (nowOver != mOverDismiss) {
                        mOverDismiss = nowOver;
                        if (nowOver) {
                            mDismissBg.setColor(Color.parseColor("#DDE11D48"));
                            mDismissZone.animate().scaleX(1.22f).scaleY(1.22f).setDuration(120).start();
                            try { mRobotView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); } catch (Exception ignored) {}
                        } else {
                            mDismissBg.setColor(Color.parseColor("#CC141414"));
                            mDismissZone.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        }
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mDragging = false;
                    mRobotView.animate().scaleX(1f).scaleY(1f).setDuration(180)
                        .setInterpolator(new OvershootInterpolator(1.6f)).start();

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
                        triggerTempExpr(EXPR_WINK, 500);
                        openFullApp();
                        return true;
                    }

                    if (Math.hypot(vx, vy) > 160f) {
                        startPhysics(vx, vy);
                    } else {
                        mRobotView.setTiltDeg(0f);
                        mRobotView.setAntennaBend(0f);
                        animateLook(0f, 0f, 220);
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
        stopTalkAnim();
        if (mBreathAnimator != null) mBreathAnimator.cancel();
        if (mBlinkAnimator != null) mBlinkAnimator.cancel();
        if (mGlanceAnimator != null) mGlanceAnimator.cancel();
        if (mShakeAnimator != null) mShakeAnimator.cancel();
        if (mBounceAnimator != null) mBounceAnimator.cancel();
        mMainHandler.removeCallbacksAndMessages(null);
        safeRemoveView(mRobotView);
        safeRemoveView(mDismissZone);
        mRobotView = null;
        mDismissZone = null;
        if (sInstance == this) sInstance = null;
    }
}
