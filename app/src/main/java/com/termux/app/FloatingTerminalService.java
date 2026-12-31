package com.termux.app;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.PixelFormat;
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
import android.view.animation.OvershootInterpolator;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.util.regex.Pattern;

/**
 * Playful, 60/120 FPS Carrom-physics floating status bubble (Dynamic Island Circle <-> Pill).
 * Reads real live status directly from the active TerminalSession buffer (zero fake text),
 * supports smooth inertia glide + elastic wall bounce, and a bottom dismiss zone.
 */
public final class FloatingTerminalService extends Service implements Choreographer.FrameCallback {

    private static final String LOG_TAG = "FloatingTerminalService";
    public static final String ACTION_CLOSE = "com.termuxultra.free.ACTION_CLOSE_FLOAT";

    private static final int STATE_IDLE = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_DONE = 2;
    private static final int STATE_ERROR = 3;

    private static final int COLOR_RING_IDLE = Color.parseColor("#66FFFFFF");
    private static final int COLOR_RING_RUNNING = Color.parseColor("#FF60A5FA");
    private static final int COLOR_RING_DONE = Color.parseColor("#FF4ADE80");
    private static final int COLOR_RING_ERROR = Color.parseColor("#FFF87171");

    private static final Pattern ANSI_PATTERN = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern JUNK_CHARS_PATTERN = Pattern.compile("[\\u2800-\\u28FF\\u2500-\\u257F\\u2580-\\u259F\\u25A0-\\u25FF]+");

    private static volatile TerminalSession sTargetSession;
    private static volatile FloatingTerminalService sInstance;

    private WindowManager mWindowManager;
    private WindowManager.LayoutParams mParams;
    private WindowManager.LayoutParams mDismissParams;

    private LinearLayout mBubbleRoot;
    private GradientDrawable mBubbleBg;
    private FrameLayout mIconSlot;
    private TextView mIconView;
    private View mPulseDot;
    private TextView mStatusTextView;

    private FrameLayout mDismissZone;
    private GradientDrawable mDismissBg;
    private TextView mDismissIcon;

    private int mScreenW;
    private int mScreenH;
    private int mMinY;
    private int mMaxY;
    private int mBubbleSizePx;

    // Carrom physics state
    private float mPosX;
    private float mPosY;
    private float mVelX;
    private float mVelY;
    private long mLastFrameNs;
    private boolean mPhysicsRunning = false;
    private boolean mDragging = false;
    private boolean mOverDismiss = false;

    // Morph / status state
    private int mState = STATE_IDLE;
    private boolean mExpanded = false;
    private boolean mWasActive = false;
    private String mLastStatusText = "";
    private String mLastMeaningfulLine = "";
    private ValueAnimator mWidthAnimator;
    private ObjectAnimator mPulseAnimator;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Runnable mParseRunnable = this::parseAndUpdateStatus;
    private final Runnable mIdleDoneRunnable = this::markDoneIfQuiet;
    private final Runnable mCollapseRunnable = this::collapseToCircle;

    public static void setTargetSession(@Nullable TerminalSession session) {
        sTargetSession = session;
    }

    public static void notifyTextChanged(@Nullable final TerminalSession changedSession) {
        final FloatingTerminalService svc = sInstance;
        if (svc == null || changedSession == null) return;
        if (sTargetSession != changedSession) return;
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
            stopSelf();
            return START_NOT_STICKY;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Display over other apps' permission first", Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (sTargetSession == null) {
            Toast.makeText(this, "No active terminal session", Toast.LENGTH_SHORT).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        sInstance = this;
        if (mBubbleRoot == null) {
            buildBubbleOverlay();
        }
        // Immediately parse current session state on show
        mMainHandler.postDelayed(this::parseAndUpdateStatus, 120);
        return START_NOT_STICKY;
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
    private void buildBubbleOverlay() {
        mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (mWindowManager == null) {
            stopSelf();
            return;
        }

        DisplayMetrics dm = getResources().getDisplayMetrics();
        mScreenW = dm.widthPixels;
        mScreenH = dm.heightPixels;
        mBubbleSizePx = dp(48);
        mMinY = getStatusBarHeight() + dp(6);
        mMaxY = mScreenH - mBubbleSizePx - dp(36);

        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        mPosX = mScreenW - mBubbleSizePx - dp(12);
        mPosY = mScreenH * 0.30f;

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

        // Capsule/circle background
        mBubbleBg = new GradientDrawable();
        mBubbleBg.setColor(Color.parseColor("#EC0A0A0A"));
        mBubbleBg.setCornerRadius(dp(24));
        mBubbleBg.setStroke(dp(1.5f), COLOR_RING_IDLE);

        mBubbleRoot = new LinearLayout(this);
        mBubbleRoot.setOrientation(LinearLayout.HORIZONTAL);
        mBubbleRoot.setGravity(Gravity.CENTER_VERTICAL);
        mBubbleRoot.setBackground(mBubbleBg);
        mBubbleRoot.setElevation(dp(8));
        mBubbleRoot.setClipChildren(false);
        mBubbleRoot.setClipToPadding(false);

        // Fixed 48x48 left core (holds ">_", pulse dot, "✓", or "!")
        mIconSlot = new FrameLayout(this);
        mBubbleRoot.addView(mIconSlot, new LinearLayout.LayoutParams(mBubbleSizePx, mBubbleSizePx));

        mIconView = new TextView(this);
        mIconView.setText(">_");
        mIconView.setTextColor(Color.parseColor("#FF4ADE80"));
        mIconView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        mIconView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mIconView.setGravity(Gravity.CENTER);
        mIconSlot.addView(mIconView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Pulsing dot for running/thinking state
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(COLOR_RING_RUNNING);
        mPulseDot = new View(this);
        mPulseDot.setBackground(dotBg);
        mPulseDot.setVisibility(View.GONE);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER);
        mIconSlot.addView(mPulseDot, dotLp);

        // Expandable single-line status text
        mStatusTextView = new TextView(this);
        mStatusTextView.setTextColor(Color.parseColor("#FFF5F5F5"));
        mStatusTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mStatusTextView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mStatusTextView.setSingleLine(true);
        mStatusTextView.setEllipsize(TextUtils.TruncateAt.END);
        mStatusTextView.setPadding(0, 0, dp(16), 0);
        mStatusTextView.setAlpha(0f);
        mStatusTextView.setVisibility(View.GONE);
        mBubbleRoot.addView(mStatusTextView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mBubbleRoot.setOnTouchListener(new CarromTouchListener());

        // Messenger-style bottom dismiss target ("×")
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
        mDismissBg.setStroke(dp(1.5f), Color.parseColor("#AAFFFFFF"));

        mDismissZone = new FrameLayout(this);
        mDismissZone.setBackground(mDismissBg);
        mDismissZone.setAlpha(0f);
        mDismissZone.setScaleX(0.6f);
        mDismissZone.setScaleY(0.6f);
        mDismissZone.setVisibility(View.GONE);

        mDismissIcon = new TextView(this);
        mDismissIcon.setText("×");
        mDismissIcon.setTextColor(Color.WHITE);
        mDismissIcon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        mDismissIcon.setGravity(Gravity.CENTER);
        mDismissZone.addView(mDismissIcon, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        try {
            mWindowManager.addView(mDismissZone, mDismissParams);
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

        // Smooth carrom-board friction
        float damping = (float) Math.pow(0.085, dt);
        mVelX *= damping;
        mVelY *= damping;

        mPosX += mVelX * dt;
        mPosY += mVelY * dt;

        int maxX = Math.max(dp(4), mScreenW - Math.max(mBubbleSizePx, mParams.width) - dp(4));
        boolean bounced = false;
        final float restitution = 0.62f;

        if (mPosX < dp(4)) {
            mPosX = dp(4);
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

        String raw = "";
        try {
            int rows = emu.mRows;
            int cols = emu.mColumns;
            if (rows > 0 && cols > 0) {
                raw = screen.getSelectedText(0, Math.max(0, rows - 20), Math.max(0, cols - 1), rows - 1, false);
            }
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
        String lower = bestLine.toLowerCase(java.util.Locale.US);

        boolean looksError = lower.contains("error:") || lower.contains("failed") ||
            lower.contains("exception") || lower.contains("permission denied") ||
            lower.contains("context deadline exceeded") || lower.contains("fatal:") ||
            lower.contains("not found");

        if (looksError) {
            mWasActive = false;
            mLastMeaningfulLine = bestLine;
            applyState(STATE_ERROR, bestLine, true);
            mMainHandler.removeCallbacks(mCollapseRunnable);
            mMainHandler.postDelayed(mCollapseRunnable, 4500);
        } else if (isPromptAtBottom && mWasActive) {
            mWasActive = false;
            String doneMsg = mLastMeaningfulLine.isEmpty() ? "Done" : "Done · " + mLastMeaningfulLine;
            applyState(STATE_DONE, doneMsg, true);
            mMainHandler.removeCallbacks(mCollapseRunnable);
            mMainHandler.postDelayed(mCollapseRunnable, 3600);
        } else if (!isPromptAtBottom) {
            mWasActive = true;
            mLastMeaningfulLine = bestLine;
            applyState(STATE_RUNNING, bestLine, true);
            mMainHandler.removeCallbacks(mCollapseRunnable);
        }
    }

    private void markDoneIfQuiet() {
        if (!mWasActive) return;
        mWasActive = false;
        String doneMsg = mLastMeaningfulLine.isEmpty() ? "Done" : "Done · " + mLastMeaningfulLine;
        applyState(STATE_DONE, doneMsg, true);
        mMainHandler.removeCallbacks(mCollapseRunnable);
        mMainHandler.postDelayed(mCollapseRunnable, 3400);
    }

    private String cleanTerminalLine(String input) {
        if (input == null) return "";
        String s = ANSI_PATTERN.matcher(input).replaceAll("");
        s = JUNK_CHARS_PATTERN.matcher(s).replaceAll(" ");
        s = s.replace('\t', ' ').replaceAll("\\s{2,}", " ").trim();
        if (s.length() < 2) return "";
        // Skip pure punctuation separators
        if (s.replaceAll("[-=_*#~.|:;>+\\s]+", "").isEmpty()) return "";
        return s;
    }

    private boolean isShellPrompt(String line) {
        return line.equals("$") || line.equals("#") || line.endsWith(" $") ||
            line.endsWith(" #") || line.equals("~ $") || line.equals("~ #") ||
            line.matches("^\\S+\\s*[\\$#]$");
    }

    // ==================== Smooth Circle <-> Pill Morph ====================

    private void applyState(int newState, String text, boolean expand) {
        mState = newState;
        mLastStatusText = text == null ? "" : text;

        int ringColor = COLOR_RING_IDLE;
        switch (newState) {
            case STATE_RUNNING: ringColor = COLOR_RING_RUNNING; break;
            case STATE_DONE: ringColor = COLOR_RING_DONE; break;
            case STATE_ERROR: ringColor = COLOR_RING_ERROR; break;
            default: break;
        }
        mBubbleBg.setStroke(dp(1.5f), ringColor);

        if (newState == STATE_RUNNING) {
            mIconView.setVisibility(View.GONE);
            mPulseDot.setVisibility(View.VISIBLE);
            startPulseDot();
        } else {
            stopPulseDot();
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

        if (expand && !mDragging && !mLastStatusText.isEmpty()) {
            expandToPill(mLastStatusText);
        }
    }

    private void expandToPill(String text) {
        if (mBubbleRoot == null || mWindowManager == null) return;
        mStatusTextView.setText(text);
        mStatusTextView.setVisibility(View.VISIBLE);

        // Measure desired pill width
        int maxPillW = Math.min(dp(260), mScreenW - dp(24));
        int textMaxW = maxPillW - mBubbleSizePx - dp(16);
        mStatusTextView.setMaxWidth(textMaxW);
        mStatusTextView.measure(
            View.MeasureSpec.makeMeasureSpec(textMaxW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(mBubbleSizePx, View.MeasureSpec.AT_MOST)
        );
        int targetW = Math.max(mBubbleSizePx + dp(64), Math.min(maxPillW, mBubbleSizePx + mStatusTextView.getMeasuredWidth() + dp(18)));

        // Keep pill inside right edge
        if (mPosX + targetW > mScreenW - dp(8)) {
            mPosX = Math.max(dp(8), mScreenW - targetW - dp(8));
            mParams.x = Math.round(mPosX);
        }

        mExpanded = true;
        animateBubbleWidth(targetW, true);
    }

    private void collapseToCircle() {
        if (mBubbleRoot == null || mWindowManager == null) return;
        mExpanded = false;
        mState = STATE_IDLE;
        stopPulseDot();
        mPulseDot.setVisibility(View.GONE);
        mIconView.setVisibility(View.VISIBLE);
        mIconView.setText(">_");
        mIconView.setTextColor(COLOR_RING_DONE);
        mBubbleBg.setStroke(dp(1.5f), COLOR_RING_IDLE);
        animateBubbleWidth(mBubbleSizePx, false);
    }

    private void animateBubbleWidth(int targetW, boolean showText) {
        if (mWidthAnimator != null) mWidthAnimator.cancel();
        int startW = mParams.width;
        if (startW == targetW) {
            mStatusTextView.setAlpha(showText ? 1f : 0f);
            if (!showText) mStatusTextView.setVisibility(View.GONE);
            return;
        }
        mStatusTextView.animate().alpha(showText ? 1f : 0f).setDuration(showText ? 180 : 120).start();

        mWidthAnimator = ValueAnimator.ofInt(startW, targetW);
        mWidthAnimator.setDuration(showText ? 260 : 210);
        mWidthAnimator.setInterpolator(showText ? new OvershootInterpolator(0.8f) : new AccelerateDecelerateInterpolator());
        mWidthAnimator.addUpdateListener(anim -> {
            mParams.width = (int) anim.getAnimatedValue();
            if (mPosX + mParams.width > mScreenW - dp(4)) {
                mPosX = Math.max(dp(4), mScreenW - mParams.width - dp(4));
                mParams.x = Math.round(mPosX);
            }
            try {
                if (mBubbleRoot != null && mWindowManager != null) {
                    mWindowManager.updateViewLayout(mBubbleRoot, mParams);
                }
            } catch (Exception ignored) {}
        });
        mWidthAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (!showText && mStatusTextView != null) {
                    mStatusTextView.setVisibility(View.GONE);
                }
            }
        });
        mWidthAnimator.start();
    }

    private void startPulseDot() {
        if (mPulseAnimator != null && mPulseAnimator.isRunning()) return;
        mPulseAnimator = ObjectAnimator.ofFloat(mPulseDot, "alpha", 1f, 0.25f);
        mPulseAnimator.setDuration(550);
        mPulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        mPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        mPulseAnimator.start();
    }

    private void stopPulseDot() {
        if (mPulseAnimator != null) {
            mPulseAnimator.cancel();
            mPulseAnimator = null;
        }
        if (mPulseDot != null) mPulseDot.setAlpha(1f);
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
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
        stopSelf();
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

                    // Playful squish down feedback
                    mBubbleRoot.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start();
                    // Collapse while dragging so carrom circle glides smoothly
                    if (mExpanded) {
                        mExpanded = false;
                        animateBubbleWidth(mBubbleSizePx, false);
                    }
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

                    // Check proximity to bottom dismiss "×" circle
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
                        stopSelf();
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

                    // Launch 60/120 FPS carrom inertia glide + elastic wall bounce
                    if (Math.hypot(vx, vy) > 160f) {
                        startPhysics(vx, vy);
                    }
                    return true;

                default:
                    return false;
            }
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopPhysics();
        stopPulseDot();
        mMainHandler.removeCallbacksAndMessages(null);
        if (mWidthAnimator != null) mWidthAnimator.cancel();
        if (mWindowManager != null) {
            try {
                if (mBubbleRoot != null && mBubbleRoot.getParent() != null) {
                    mWindowManager.removeView(mBubbleRoot);
                }
            } catch (Exception ignored) {}
            try {
                if (mDismissZone != null && mDismissZone.getParent() != null) {
                    mWindowManager.removeView(mDismissZone);
                }
            } catch (Exception ignored) {}
        }
        mBubbleRoot = null;
        mDismissZone = null;
        if (sInstance == this) sInstance = null;
    }
}
