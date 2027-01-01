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
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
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
 * Premium 48x48dp obsidian floating AI robot bubble (hardware-accelerated custom
 * Canvas LED robot eyes — zero emojis, zero terminal ">_" logo) + cardless bare
 * floating status text + agy-smart TUI parser + 60/120 FPS Carrom physics.
 *
 * Reacts naturally over time (organic blinking, curious glances, scanning eyes,
 * focused visor glow, surprised wall-bounce eyes, happy vector smile on Done,
 * alert shake on Error).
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

    // Pure vector robot expressions (zero emojis)
    private static final int EXPR_NORMAL = 0;
    private static final int EXPR_THINKING = 1;
    private static final int EXPR_SCANNING = 2;
    private static final int EXPR_FOCUSED = 3;
    private static final int EXPR_HAPPY = 4;
    private static final int EXPR_ERROR = 5;
    private static final int EXPR_SURPRISED = 6;

    private static final int COLOR_BG_CIRCLE = Color.parseColor("#F20A0B0F");
    private static final int COLOR_RIM_IDLE = Color.parseColor("#55FFFFFF");
    private static final int COLOR_BLUE = Color.parseColor("#FF60A5FA");
    private static final int COLOR_CYAN = Color.parseColor("#FF67E8F9");
    private static final int COLOR_GREEN = Color.parseColor("#FF4ADE80");
    private static final int COLOR_RED = Color.parseColor("#FFF87171");

    private static final long IDLE_DONE_NORMAL_MS = 4500L;
    private static final long IDLE_DONE_TUI_MS = 12000L;

    private static final Pattern ANSI_PATTERN = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern JUNK_CHARS_PATTERN = Pattern.compile("[\\u2800-\\u28FF\\u2500-\\u257F\\u2580-\\u259F\\u25A0-\\u25FF\\u2502\\u2503\\u256D-\\u2570]+");
    private static final Pattern LEADING_BULLET_PATTERN = Pattern.compile("^[•·▸▹►▶❯›>\\-*+]+\\s*");
    private static final Pattern TOKEN_COUNTER_PATTERN = Pattern.compile("^\\d+(\\.\\d+)?[kKmM]?\\s*/\\s*\\d+(\\.\\d+)?[kKmM]?(\\s+tokens?)?.*$");

    private static volatile TerminalSession sTargetSession;
    private static volatile FloatingTerminalService sInstance;

    private WindowManager mWindowManager;
    private WindowManager.LayoutParams mParams;
    private WindowManager.LayoutParams mTextParams;
    private WindowManager.LayoutParams mDismissParams;

    // Premium animated OLED robot face circle (48dp + 7dp glow padding = 62dp window)
    private RobotBubbleView mBubbleView;

    // Cardless bare floating text (zero box, zero pill, zero border)
    private TextView mStatusTextView;

    // Bottom dismiss target ("×")
    private FrameLayout mDismissZone;
    private GradientDrawable mDismissBg;

    private int mScreenW;
    private int mScreenH;
    private int mMinY;
    private int mMaxY;
    private int mCircleDiameterPx;
    private int mGlowPadPx;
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

    // Robot state
    private int mState = STATE_IDLE;
    private int mExpression = EXPR_NORMAL;
    private int mSavedExpression = EXPR_NORMAL;
    private boolean mTextVisible = false;
    private boolean mWasActive = false;
    private boolean mInTuiSession = false;
    private String mActiveText = "";
    private String mLastMeaningfulLine = "";
    private final Random mRandom = new Random();

    // Animators
    private ValueAnimator mSpinAnimator;
    private ValueAnimator mBlinkAnimator;
    private ValueAnimator mGlanceAnimator;
    private ValueAnimator mScanAnimator;
    private ValueAnimator mShakeAnimator;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mParseRunnable = this::parseAndUpdateStatus;
    private final Runnable mIdleDoneRunnable = this::markDoneIfQuiet;
    private final Runnable mHideToIdleRunnable = this::resetToIdle;
    private final Runnable mBlinkLoopRunnable = this::performNaturalBlink;
    private final Runnable mIdleGlanceRunnable = this::performIdleGlance;
    private final Runnable mClearSurpriseRunnable = this::restoreFromSurprise;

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
        if (mBubbleView == null) {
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
            if (mBubbleView == null) {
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
                    "Floating Bubble",
                    NotificationManager.IMPORTANCE_MIN
                );
                channel.setDescription("Keeps the Termux Ultra floating robot bubble active");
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
        mCircleDiameterPx = dp(48);
        mGlowPadPx = dp(7);
        mWindowSizePx = mCircleDiameterPx + mGlowPadPx * 2;
        mMinY = getStatusBarHeight() + dp(4);
        mMaxY = mScreenH - mWindowSizePx - dp(32);

        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        // 1. Premium OLED animated robot circle
        mPosX = mScreenW - mWindowSizePx - dp(8);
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

        mBubbleView = new RobotBubbleView(this);
        mBubbleView.setOnTouchListener(new CarromTouchListener());

        // 2. Bare cardless floating status text (ZERO box, ZERO border, ZERO pill)
        mTextParams = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        mTextParams.gravity = Gravity.TOP | Gravity.START;

        mStatusTextView = new TextView(this);
        mStatusTextView.setBackgroundColor(Color.TRANSPARENT);
        mStatusTextView.setTextColor(Color.parseColor("#FFF8FAFC"));
        mStatusTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mStatusTextView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mStatusTextView.setSingleLine(true);
        mStatusTextView.setEllipsize(TextUtils.TruncateAt.END);
        mStatusTextView.setShadowLayer(dpf(4f), 0f, dpf(1.2f), Color.parseColor("#E6000000"));
        mStatusTextView.setPadding(dp(4), dp(2), dp(4), dp(2));
        mStatusTextView.setAlpha(0f);
        mStatusTextView.setVisibility(View.GONE);

        // 3. Bottom dismiss target ("×")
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
            mWindowManager.addView(mStatusTextView, mTextParams);
            mWindowManager.addView(mBubbleView, mParams);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to add bubble overlay: " + e.getMessage());
            stopSelf();
        }
    }

    // ==================== Premium OLED Vector Robot Face ====================

    private final class RobotBubbleView extends View {
        private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mVisorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mEyePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mEyeGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mSmilePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mAntennaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final RectF mArcRect = new RectF();
        private final RectF mVisorRect = new RectF();
        private final RectF mEyeRect = new RectF();
        private final Path mPath = new Path();

        private float mSpinAngle = 0f;
        private float mBlinkScale = 1f;
        private float mLookX = 0f;
        private float mLookY = 0f;
        private float mShakeX = 0f;

        RobotBubbleView(Context context) {
            super(context);

            mBgPaint.setStyle(Paint.Style.FILL);
            mBgPaint.setColor(COLOR_BG_CIRCLE);

            mVisorPaint.setStyle(Paint.Style.FILL);
            mVisorPaint.setColor(Color.parseColor("#FF050608"));

            mRingPaint.setStyle(Paint.Style.STROKE);
            mRingPaint.setStrokeCap(Paint.Cap.ROUND);

            mGlowPaint.setStyle(Paint.Style.STROKE);
            mGlowPaint.setStrokeCap(Paint.Cap.ROUND);

            mArcPaint.setStyle(Paint.Style.STROKE);
            mArcPaint.setStrokeCap(Paint.Cap.ROUND);

            mEyePaint.setStyle(Paint.Style.FILL);
            mEyeGlowPaint.setStyle(Paint.Style.FILL);

            mSmilePaint.setStyle(Paint.Style.STROKE);
            mSmilePaint.setStrokeCap(Paint.Cap.ROUND);
            mSmilePaint.setStrokeJoin(Paint.Join.ROUND);

            mAntennaPaint.setStyle(Paint.Style.FILL);
        }

        void setSpinAngle(float angle) { mSpinAngle = angle; invalidate(); }
        void setBlinkScale(float scale) { mBlinkScale = scale; invalidate(); }
        void setLookX(float x) { mLookX = x; invalidate(); }
        void setLookY(float y) { mLookY = y; invalidate(); }
        void setShakeX(float x) { mShakeX = x; invalidate(); }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float radius = mCircleDiameterPx / 2f;

            // Soft layered ambient dark shadow
            mGlowPaint.setColor(Color.parseColor("#38000000"));
            mGlowPaint.setStrokeWidth(dpf(5f));
            canvas.drawCircle(cx, cy + dpf(1.5f), radius - dpf(1f), mGlowPaint);

            // Obsidian matte robot body circle
            canvas.drawCircle(cx, cy, radius, mBgPaint);

            // Subtle inner dark glass visor (gives authentic sleek AI bot depth)
            float visorW = dpf(31f);
            float visorH = dpf(20f);
            mVisorRect.set(cx - visorW / 2f, cy - visorH / 2f, cx + visorW / 2f, cy + visorH / 2f);
            canvas.drawRoundRect(mVisorRect, dpf(10f), dpf(10f), mVisorPaint);

            // Very delicate visor rim highlight
            mRingPaint.setColor(Color.parseColor("#18FFFFFF"));
            mRingPaint.setStrokeWidth(dpf(0.8f));
            canvas.drawRoundRect(mVisorRect, dpf(10f), dpf(10f), mRingPaint);

            // Outer ring & state glow
            int eyeColor;
            int eyeGlowColor;
            if (mState == STATE_RUNNING) {
                mRingPaint.setColor(Color.parseColor("#2A60A5FA"));
                mRingPaint.setStrokeWidth(dpf(1.4f));
                canvas.drawCircle(cx, cy, radius - dpf(0.7f), mRingPaint);

                float arcR = radius - dpf(1.4f);
                mArcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR);
                mGlowPaint.setColor(Color.parseColor("#3360A5FA"));
                mGlowPaint.setStrokeWidth(dpf(5.5f));
                canvas.drawArc(mArcRect, mSpinAngle, 120f, false, mGlowPaint);

                mArcPaint.setColor(COLOR_BLUE);
                mArcPaint.setStrokeWidth(dpf(2.1f));
                canvas.drawArc(mArcRect, mSpinAngle, 120f, false, mArcPaint);

                eyeColor = (mExpression == EXPR_SCANNING) ? COLOR_CYAN : COLOR_BLUE;
                eyeGlowColor = (mExpression == EXPR_SCANNING)
                    ? Color.parseColor("#4467E8F9") : Color.parseColor("#4460A5FA");

            } else if (mState == STATE_DONE) {
                mGlowPaint.setColor(Color.parseColor("#284ADE80"));
                mGlowPaint.setStrokeWidth(dpf(9f));
                canvas.drawCircle(cx, cy, radius, mGlowPaint);

                mGlowPaint.setColor(Color.parseColor("#444ADE80"));
                mGlowPaint.setStrokeWidth(dpf(4.6f));
                canvas.drawCircle(cx, cy, radius - dpf(0.6f), mGlowPaint);

                mRingPaint.setColor(COLOR_GREEN);
                mRingPaint.setStrokeWidth(dpf(2.2f));
                canvas.drawCircle(cx, cy, radius - dpf(1.1f), mRingPaint);

                eyeColor = COLOR_GREEN;
                eyeGlowColor = Color.parseColor("#444ADE80");

            } else if (mState == STATE_ERROR) {
                mGlowPaint.setColor(Color.parseColor("#28F87171"));
                mGlowPaint.setStrokeWidth(dpf(9f));
                canvas.drawCircle(cx, cy, radius, mGlowPaint);

                mGlowPaint.setColor(Color.parseColor("#44F87171"));
                mGlowPaint.setStrokeWidth(dpf(4.6f));
                canvas.drawCircle(cx, cy, radius - dpf(0.6f), mGlowPaint);

                mRingPaint.setColor(COLOR_RED);
                mRingPaint.setStrokeWidth(dpf(2.2f));
                canvas.drawCircle(cx, cy, radius - dpf(1.1f), mRingPaint);

                eyeColor = COLOR_RED;
                eyeGlowColor = Color.parseColor("#44F87171");

            } else {
                // Idle: thin frosted rim + sleek subtle white-emerald LED robot eyes
                mRingPaint.setColor(COLOR_RIM_IDLE);
                mRingPaint.setStrokeWidth(dpf(1.3f));
                canvas.drawCircle(cx, cy, radius - dpf(0.65f), mRingPaint);

                eyeColor = Color.parseColor("#FFE2F8EC");
                eyeGlowColor = Color.parseColor("#354ADE80");
            }

            // Tiny sleek forehead sensor LED dot (adds subtle premium bot character)
            mAntennaPaint.setColor(mState == STATE_ERROR ? COLOR_RED
                : (mState == STATE_RUNNING ? COLOR_BLUE : COLOR_GREEN));
            canvas.drawCircle(cx + dpf(mShakeX * 0.4f), cy - dpf(15.2f), dpf(1.3f), mAntennaPaint);

            // Draw expressive robot eyes centered inside the visor
            float fx = cx + dpf(mLookX) + dpf(mShakeX);
            float fy = cy + dpf(mLookY);
            float eyeGap = dpf(6.1f);
            float leftCx = fx - eyeGap;
            float rightCx = fx + eyeGap;

            mEyePaint.setColor(eyeColor);
            mEyeGlowPaint.setColor(eyeGlowColor);
            mSmilePaint.setColor(eyeColor);

            if (mExpression == EXPR_HAPPY) {
                // Joyful curved "^  ^" vector robot smile eyes
                mSmilePaint.setStrokeWidth(dpf(2.5f));
                mPath.reset();
                mPath.moveTo(leftCx - dpf(3.4f), fy + dpf(1.8f));
                mPath.quadTo(leftCx, fy - dpf(3.8f), leftCx + dpf(3.4f), fy + dpf(1.8f));
                canvas.drawPath(mPath, mSmilePaint);

                mPath.reset();
                mPath.moveTo(rightCx - dpf(3.4f), fy + dpf(1.8f));
                mPath.quadTo(rightCx, fy - dpf(3.8f), rightCx + dpf(3.4f), fy + dpf(1.8f));
                canvas.drawPath(mPath, mSmilePaint);

            } else if (mExpression == EXPR_ERROR) {
                // Sharp slanted alert robot eyes (expressive, clean, zero emoji)
                mSmilePaint.setStrokeWidth(dpf(2.6f));
                canvas.drawLine(leftCx - dpf(3.2f), fy - dpf(2.2f), leftCx + dpf(3.0f), fy + dpf(1.8f), mSmilePaint);
                canvas.drawLine(rightCx + dpf(3.2f), fy - dpf(2.2f), rightCx - dpf(3.0f), fy + dpf(1.8f), mSmilePaint);

            } else if (mExpression == EXPR_SURPRISED) {
                // Wide playful bounce-shock eyes!
                float r = dpf(3.8f);
                canvas.drawCircle(leftCx, fy, r + dpf(1.8f), mEyeGlowPaint);
                canvas.drawCircle(rightCx, fy, r + dpf(1.8f), mEyeGlowPaint);
                canvas.drawCircle(leftCx, fy, r, mEyePaint);
                canvas.drawCircle(rightCx, fy, r, mEyePaint);

            } else if (mExpression == EXPR_FOCUSED) {
                // Sleek horizontal glowing visor pill eyes (working/building)
                float ew = dpf(6.6f);
                float eh = Math.max(dpf(1.5f), dpf(5.2f) * mBlinkScale);
                drawPillEye(canvas, leftCx, fy, ew, eh);
                drawPillEye(canvas, rightCx, fy, ew, eh);

            } else if (mExpression == EXPR_THINKING) {
                // Asymmetric curious thinking eyes (left slightly smaller, looking up slightly)
                float lW = dpf(5.2f), lH = Math.max(dpf(1.4f), dpf(6.2f) * mBlinkScale);
                float rW = dpf(5.6f), rH = Math.max(dpf(1.4f), dpf(8.2f) * mBlinkScale);
                drawPillEye(canvas, leftCx, fy - dpf(0.6f), lW, lH);
                drawPillEye(canvas, rightCx, fy - dpf(1.3f), rW, rH);

            } else {
                // Normal / Idle / Scanning: crisp rounded LED pill eyes
                float ew = dpf(5.4f);
                float eh = Math.max(dpf(1.4f), dpf(8.0f) * mBlinkScale);
                drawPillEye(canvas, leftCx, fy, ew, eh);
                drawPillEye(canvas, rightCx, fy, ew, eh);
            }
        }

        private void drawPillEye(Canvas canvas, float ex, float ey, float w, float h) {
            float glowPad = dpf(1.9f);
            mEyeRect.set(ex - w / 2f - glowPad, ey - h / 2f - glowPad,
                ex + w / 2f + glowPad, ey + h / 2f + glowPad);
            canvas.drawRoundRect(mEyeRect, (w + glowPad * 2) / 2f, (w + glowPad * 2) / 2f, mEyeGlowPaint);

            mEyeRect.set(ex - w / 2f, ey - h / 2f, ex + w / 2f, ey + h / 2f);
            canvas.drawRoundRect(mEyeRect, w / 2f, w / 2f, mEyePaint);
        }
    }

    // ==================== Organic Robot Reactions & Animations ====================

    private void startOrganicLife() {
        mMainHandler.removeCallbacks(mBlinkLoopRunnable);
        mMainHandler.removeCallbacks(mIdleGlanceRunnable);
        mMainHandler.postDelayed(mBlinkLoopRunnable, 1600);
        mMainHandler.postDelayed(mIdleGlanceRunnable, 2800);
    }

    private void performNaturalBlink() {
        if (mBubbleView == null) return;
        // Skip blink on happy/error static shapes; still reschedule loop
        if (mExpression != EXPR_HAPPY && mExpression != EXPR_ERROR && mExpression != EXPR_SURPRISED) {
            if (mBlinkAnimator != null) mBlinkAnimator.cancel();
            mBlinkAnimator = ValueAnimator.ofFloat(1f, 0.12f, 1f);
            mBlinkAnimator.setDuration(170);
            mBlinkAnimator.addUpdateListener(a -> {
                if (mBubbleView != null) mBubbleView.setBlinkScale((float) a.getAnimatedValue());
            });
            mBlinkAnimator.start();
        }
        long nextDelay = 2600L + mRandom.nextInt(3200);
        mMainHandler.postDelayed(mBlinkLoopRunnable, nextDelay);
    }

    private void performIdleGlance() {
        if (mBubbleView == null) return;
        if (mState == STATE_IDLE && !mDragging && !mPhysicsRunning) {
            float targetX = (mRandom.nextInt(3) - 1) * 2.2f; // -2.2, 0, or +2.2dp
            float targetY = mRandom.nextBoolean() ? 0f : -1.0f;
            animateLook(targetX, targetY, 260);
        }
        long nextDelay = 3000L + mRandom.nextInt(3600);
        mMainHandler.postDelayed(mIdleGlanceRunnable, nextDelay);
    }

    private void animateLook(float targetX, float targetY, long durationMs) {
        if (mBubbleView == null) return;
        if (mGlanceAnimator != null) mGlanceAnimator.cancel();
        float startX = mBubbleView.mLookX;
        float startY = mBubbleView.mLookY;
        mGlanceAnimator = ValueAnimator.ofFloat(0f, 1f);
        mGlanceAnimator.setDuration(durationMs);
        mGlanceAnimator.setInterpolator(new DecelerateInterpolator());
        mGlanceAnimator.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            if (mBubbleView != null) {
                mBubbleView.setLookX(startX + (targetX - startX) * f);
                mBubbleView.setLookY(startY + (targetY - startY) * f);
            }
        });
        mGlanceAnimator.start();
    }

    private void startRunningAnim() {
        if (mSpinAnimator == null) {
            mSpinAnimator = ValueAnimator.ofFloat(0f, 360f);
            mSpinAnimator.setDuration(1050);
            mSpinAnimator.setRepeatCount(ValueAnimator.INFINITE);
            mSpinAnimator.setInterpolator(new LinearInterpolator());
            mSpinAnimator.addUpdateListener(a -> {
                if (mBubbleView != null) mBubbleView.setSpinAngle((float) a.getAnimatedValue());
            });
        }
        if (!mSpinAnimator.isRunning()) mSpinAnimator.start();
    }

    private void stopRunningAnim() {
        if (mSpinAnimator != null && mSpinAnimator.isRunning()) mSpinAnimator.cancel();
        stopScanAnim();
    }

    private void startScanAnim() {
        if (mScanAnimator != null && mScanAnimator.isRunning()) return;
        mScanAnimator = ValueAnimator.ofFloat(-2.8f, 2.8f);
        mScanAnimator.setDuration(850);
        mScanAnimator.setRepeatMode(ValueAnimator.REVERSE);
        mScanAnimator.setRepeatCount(ValueAnimator.INFINITE);
        mScanAnimator.addUpdateListener(a -> {
            if (mBubbleView != null && mExpression == EXPR_SCANNING) {
                mBubbleView.setLookX((float) a.getAnimatedValue());
                mBubbleView.setLookY(0f);
            }
        });
        mScanAnimator.start();
    }

    private void stopScanAnim() {
        if (mScanAnimator != null && mScanAnimator.isRunning()) mScanAnimator.cancel();
    }

    private void triggerErrorShake() {
        if (mShakeAnimator != null) mShakeAnimator.cancel();
        mShakeAnimator = ValueAnimator.ofFloat(0f, -3.2f, 3.2f, -2.2f, 2.2f, -1f, 0f);
        mShakeAnimator.setDuration(360);
        mShakeAnimator.addUpdateListener(a -> {
            if (mBubbleView != null) mBubbleView.setShakeX((float) a.getAnimatedValue());
        });
        mShakeAnimator.start();
    }

    private void triggerSurpriseBounce(float dirX) {
        if (mExpression == EXPR_ERROR || mExpression == EXPR_HAPPY) return;
        if (mExpression != EXPR_SURPRISED) {
            mSavedExpression = mExpression;
        }
        mExpression = EXPR_SURPRISED;
        animateLook(clamp(dirX * 1.8f, -2.4f, 2.4f), -0.5f, 120);
        if (mBubbleView != null) mBubbleView.invalidate();
        mMainHandler.removeCallbacks(mClearSurpriseRunnable);
        mMainHandler.postDelayed(mClearSurpriseRunnable, 360);
    }

    private void restoreFromSurprise() {
        if (mExpression == EXPR_SURPRISED) {
            mExpression = mSavedExpression;
            animateLook(0f, 0f, 220);
            if (mBubbleView != null) mBubbleView.invalidate();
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
        if (!mPhysicsRunning || mBubbleView == null || mWindowManager == null) {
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

        float minX = -mGlowPadPx + dp(4);
        float maxX = mScreenW - mWindowSizePx + mGlowPadPx - dp(4);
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

        if (bounced && Math.hypot(mVelX, mVelY) > 260f) {
            triggerSurpriseBounce(bounceDirX);
            try {
                mBubbleView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } catch (Exception ignored) {}
        }

        mParams.x = Math.round(mPosX);
        mParams.y = Math.round(mPosY);
        try {
            mWindowManager.updateViewLayout(mBubbleView, mParams);
        } catch (Exception ignored) {
            stopPhysics();
            return;
        }

        if (Math.hypot(mVelX, mVelY) > 45f) {
            Choreographer.getInstance().postFrameCallback(this);
        } else {
            mPhysicsRunning = false;
            if (!mDragging && mState != STATE_IDLE && !mActiveText.isEmpty()) {
                showOrUpdateBareText(mState, mActiveText);
            }
        }
    }

    private float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    // ==================== agy-Smart Live Terminal Status Parsing ====================

    private void scheduleStatusParse() {
        mMainHandler.removeCallbacks(mParseRunnable);
        mMainHandler.postDelayed(mParseRunnable, 220);
        mMainHandler.removeCallbacks(mIdleDoneRunnable);
        long idleTimeout = mInTuiSession ? IDLE_DONE_TUI_MS : IDLE_DONE_NORMAL_MS;
        mMainHandler.postDelayed(mIdleDoneRunnable, idleTimeout);
    }

    private void parseAndUpdateStatus() {
        TerminalSession session = sTargetSession;
        if (session == null || mBubbleView == null) return;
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

        String rawLower = raw.toLowerCase(Locale.US);
        mInTuiSession = isTuiScreen(rawLower);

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
            String compact = compactDisplayLine(cleaned);
            if (compact.isEmpty()) continue;

            if (fallbackLine.isEmpty()) fallbackLine = compact;
            if (isHighSignalActivity(compact)) {
                activityLine = compact;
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
            applyState(STATE_ERROR, EXPR_ERROR, bestLine, newlyErrored);
            mMainHandler.removeCallbacks(mHideToIdleRunnable);
            mMainHandler.postDelayed(mHideToIdleRunnable, 4800);
        } else if ((isPromptAtBottom && mWasActive) || (looksDone && mInTuiSession && mWasActive)) {
            mWasActive = false;
            String doneMsg = bestLine.toLowerCase(Locale.US).startsWith("done")
                ? bestLine : "Done · " + bestLine;
            applyState(STATE_DONE, EXPR_HAPPY, doneMsg, true);
            mMainHandler.removeCallbacks(mHideToIdleRunnable);
            mMainHandler.postDelayed(mHideToIdleRunnable, 3800);
        } else if (!isPromptAtBottom) {
            mWasActive = true;
            mLastMeaningfulLine = bestLine;
            int expr = pickRobotExpression(bestLine);
            applyState(STATE_RUNNING, expr, bestLine, false);
            mMainHandler.removeCallbacks(mHideToIdleRunnable);

            mMainHandler.removeCallbacks(mIdleDoneRunnable);
            mMainHandler.postDelayed(mIdleDoneRunnable, mInTuiSession ? IDLE_DONE_TUI_MS : IDLE_DONE_NORMAL_MS);
        }
    }

    private void markDoneIfQuiet() {
        if (!mWasActive) return;
        mWasActive = false;
        String base = mLastMeaningfulLine.isEmpty() ? "Done" : mLastMeaningfulLine;
        String doneMsg = base.toLowerCase(Locale.US).startsWith("done") ? base : "Done · " + base;
        applyState(STATE_DONE, EXPR_HAPPY, doneMsg, true);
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

    private String compactDisplayLine(String line) {
        return line
            .replace("/data/data/com.termuxultra.free/files/home", "~")
            .replace("/data/data/com.termux/files/home", "~")
            .replace("/storage/emulated/0", "sdcard")
            .trim();
    }

    private boolean isShellPrompt(String line) {
        return line.equals("$") || line.equals("#") || line.endsWith(" $") ||
            line.endsWith(" #") || line.equals("~ $") || line.equals("~ #") ||
            line.matches("^\\S+\\s*[\\$#]$");
    }

    // ==================== State & Bare Cardless Floating Text ====================

    private void applyState(int newState, int newExpr, String text, boolean hapticFeedback) {
        boolean exprChanged = (newExpr != mExpression);
        mState = newState;
        mExpression = newExpr;
        mSavedExpression = newExpr;
        mActiveText = text == null ? "" : text;

        if (newState == STATE_RUNNING) {
            startRunningAnim();
            if (newExpr == EXPR_SCANNING) {
                startScanAnim();
            } else {
                stopScanAnim();
                if (newExpr == EXPR_THINKING) {
                    animateLook(mRandom.nextBoolean() ? -1.4f : 1.4f, -1.2f, 240);
                } else {
                    animateLook(0f, 0f, 200);
                }
            }
        } else {
            stopRunningAnim();
            animateLook(0f, 0f, 180);
            if (newState == STATE_DONE && exprChanged && mBubbleView != null) {
                // Playful subtle happy bounce
                mBubbleView.animate().scaleX(1.1f).scaleY(1.1f).setDuration(140)
                    .withEndAction(() -> {
                        if (mBubbleView != null) {
                            mBubbleView.animate().scaleX(1f).scaleY(1f).setDuration(220)
                                .setInterpolator(new OvershootInterpolator(1.6f)).start();
                        }
                    }).start();
            } else if (newState == STATE_ERROR && hapticFeedback) {
                triggerErrorShake();
            }
            if (mBubbleView != null) mBubbleView.invalidate();
        }

        if (hapticFeedback && mBubbleView != null) {
            try {
                mBubbleView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (newState == STATE_ERROR) {
                    mMainHandler.postDelayed(() -> {
                        if (mBubbleView != null) {
                            try {
                                mBubbleView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            } catch (Exception ignored) {}
                        }
                    }, 110);
                }
            } catch (Exception ignored) {}
        }

        if (!mDragging && !mPhysicsRunning && !mActiveText.isEmpty() && newState != STATE_IDLE) {
            showOrUpdateBareText(newState, mActiveText);
        }
    }

    private void showOrUpdateBareText(int state, String text) {
        if (mStatusTextView == null || mWindowManager == null) return;

        int textColor = Color.parseColor("#FFF8FAFC");
        if (state == STATE_DONE) {
            textColor = Color.parseColor("#FFBBF7D0");
        } else if (state == STATE_ERROR) {
            textColor = Color.parseColor("#FFFECACA");
        } else if (state == STATE_RUNNING) {
            textColor = Color.parseColor("#FFE0F2FE");
        }
        mStatusTextView.setTextColor(textColor);

        String prevText = mStatusTextView.getText() == null ? "" : mStatusTextView.getText().toString();
        boolean changed = !text.equals(prevText);
        mStatusTextView.setText(text);

        positionBareText();

        if (!mTextVisible) {
            mTextVisible = true;
            mStatusTextView.setVisibility(View.VISIBLE);
            mStatusTextView.animate().cancel();
            mStatusTextView.setAlpha(0f);
            mStatusTextView.setTranslationY(dp(4));
            mStatusTextView.animate()
                .alpha(1f).translationY(0f)
                .setDuration(200)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        } else if (changed) {
            mStatusTextView.animate().cancel();
            mStatusTextView.setAlpha(0.25f);
            mStatusTextView.setTranslationY(dp(3));
            mStatusTextView.animate()
                .alpha(1f).translationY(0f)
                .setDuration(180)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        }
    }

    private void positionBareText() {
        int maxW = Math.min(dp(156), mScreenW - dp(24));
        mStatusTextView.setMaxWidth(maxW);
        mStatusTextView.measure(
            View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dp(32), View.MeasureSpec.AT_MOST)
        );
        int textW = Math.max(dp(24), Math.min(maxW, mStatusTextView.getMeasuredWidth()));
        int textH = Math.max(dp(16), mStatusTextView.getMeasuredHeight());

        float circleCenterX = mPosX + mWindowSizePx / 2f;
        float circleTopY = mPosY + mGlowPadPx;
        float circleBottomY = circleTopY + mCircleDiameterPx;
        boolean showBelow = circleTopY < (mMinY + textH + dp(10));

        float textY = showBelow ? (circleBottomY + dp(5)) : (circleTopY - textH - dp(6));
        textY = clamp(textY, mMinY, Math.max(mMinY, mScreenH - textH - dp(12)));

        float textX = circleCenterX - textW / 2f;
        textX = clamp(textX, dp(10), Math.max(dp(10), mScreenW - textW - dp(10)));

        mTextParams.width = textW;
        mTextParams.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        mTextParams.x = Math.round(textX);
        mTextParams.y = Math.round(textY);

        try {
            mWindowManager.updateViewLayout(mStatusTextView, mTextParams);
        } catch (Exception ignored) {}
    }

    private void hideBareTextOnly() {
        if (!mTextVisible) return;
        mTextVisible = false;
        if (mStatusTextView != null) {
            mStatusTextView.animate().cancel();
            mStatusTextView.animate()
                .alpha(0f)
                .setDuration(130)
                .withEndAction(() -> {
                    if (!mTextVisible && mStatusTextView != null) {
                        mStatusTextView.setVisibility(View.GONE);
                    }
                }).start();
        }
    }

    private void resetToIdle() {
        hideBareTextOnly();
        mState = STATE_IDLE;
        mExpression = EXPR_NORMAL;
        mSavedExpression = EXPR_NORMAL;
        mActiveText = "";
        stopRunningAnim();
        animateLook(0f, 0f, 220);
        if (mBubbleView != null) mBubbleView.invalidate();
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

                    mBubbleView.animate().scaleX(0.91f).scaleY(0.91f).setDuration(90).start();
                    hideBareTextOnly();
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

                    // Playfully glance in drag direction!
                    if (mMoved && mExpression != EXPR_HAPPY && mExpression != EXPR_ERROR && mBubbleView != null) {
                        mBubbleView.setLookX(clamp(dx * 0.03f, -2.6f, 2.6f));
                        mBubbleView.setLookY(clamp(dy * 0.02f, -1.8f, 1.8f));
                    }

                    mPosX = mStartPosX + dx;
                    mPosY = clamp(mStartPosY + dy, mMinY - dp(12), mScreenH - mWindowSizePx);
                    mParams.x = Math.round(mPosX);
                    mParams.y = Math.round(mPosY);
                    try {
                        mWindowManager.updateViewLayout(mBubbleView, mParams);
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
                            try { mBubbleView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); } catch (Exception ignored) {}
                        } else {
                            mDismissBg.setColor(Color.parseColor("#CC141414"));
                            mDismissZone.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        }
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mDragging = false;
                    mBubbleView.animate().scaleX(1f).scaleY(1f).setDuration(160)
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
                    } else {
                        animateLook(0f, 0f, 220);
                        if (mState != STATE_IDLE && !mActiveText.isEmpty()) {
                            showOrUpdateBareText(mState, mActiveText);
                        }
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
        stopRunningAnim();
        if (mBlinkAnimator != null) mBlinkAnimator.cancel();
        if (mGlanceAnimator != null) mGlanceAnimator.cancel();
        if (mShakeAnimator != null) mShakeAnimator.cancel();
        mMainHandler.removeCallbacksAndMessages(null);
        safeRemoveView(mBubbleView);
        safeRemoveView(mStatusTextView);
        safeRemoveView(mDismissZone);
        mBubbleView = null;
        mStatusTextView = null;
        mDismissZone = null;
        if (sInstance == this) sInstance = null;
    }
}
