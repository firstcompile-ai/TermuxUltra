package com.termux.app;

import android.annotation.SuppressLint;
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
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

/**
 * Floating draggable & resizable mini-terminal overlay window (built-in Termux:Float).
 * Attaches directly to the active TerminalSession inside TermuxService without killing
 * or duplicating the running shell process.
 */
public final class FloatingTerminalService extends Service {

    private static final String LOG_TAG = "FloatingTerminalService";
    public static final String ACTION_CLOSE = "com.termuxultra.free.ACTION_CLOSE_FLOAT";

    private static volatile TerminalSession sTargetSession;
    private static volatile FloatingTerminalService sInstance;

    private WindowManager mWindowManager;
    private WindowManager.LayoutParams mParams;
    private WindowManager.LayoutParams mBubbleParams;
    private LinearLayout mFloatingRoot;
    private FrameLayout mBubbleView;
    private TerminalView mTerminalView;
    private TextView mTitleView;
    private boolean mIsMinimized = false;
    private boolean mIsFocused = false;
    private int mSavedWidth;
    private int mSavedHeight;
    private float mTextSizePx;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    public static void setTargetSession(@Nullable TerminalSession session) {
        sTargetSession = session;
    }

    public static void notifyTextChanged(@Nullable final TerminalSession changedSession) {
        final FloatingTerminalService svc = sInstance;
        if (svc == null || changedSession == null) return;
        if (sTargetSession != changedSession) return;
        svc.mMainHandler.post(() -> {
            if (svc.mTerminalView != null && !svc.mIsMinimized) {
                svc.mTerminalView.onScreenUpdated();
            }
        });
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

        TerminalSession session = sTargetSession;
        if (session == null) {
            Toast.makeText(this, "No active terminal session", Toast.LENGTH_SHORT).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        sInstance = this;
        if (mFloatingRoot == null) {
            buildOverlayViews(session);
        } else if (mTerminalView != null) {
            mTerminalView.attachSession(session);
            updateTitle(session);
            if (mIsMinimized) expandFromBubble();
        }
        return START_NOT_STICKY;
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    @SuppressLint("ClickableViewAccessibility")
    private void buildOverlayViews(TerminalSession session) {
        mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (mWindowManager == null) {
            stopSelf();
            return;
        }

        DisplayMetrics dm = getResources().getDisplayMetrics();
        int width = Math.min(dp(340), (int) (dm.widthPixels * 0.90f));
        int height = Math.min(dp(250), (int) (dm.heightPixels * 0.36f));
        mSavedWidth = width;
        mSavedHeight = height;
        mTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, dm);

        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;

        mParams = new WindowManager.LayoutParams(
            width,
            height,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        mParams.gravity = Gravity.TOP | Gravity.START;
        mParams.x = (dm.widthPixels - width) / 2;
        mParams.y = dp(90);

        mBubbleParams = new WindowManager.LayoutParams(
            dp(46),
            dp(46),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        mBubbleParams.gravity = Gravity.TOP | Gravity.START;
        mBubbleParams.x = dm.widthPixels - dp(58);
        mBubbleParams.y = dp(180);

        // Card container
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#F2000000"));
        cardBg.setCornerRadius(dp(12));
        cardBg.setStroke(dp(1), Color.parseColor("#44FFFFFF"));

        mFloatingRoot = new LinearLayout(this);
        mFloatingRoot.setOrientation(LinearLayout.VERTICAL);
        mFloatingRoot.setBackground(cardBg);
        mFloatingRoot.setClipToOutline(true);

        // Header bar (draggable)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.parseColor("#FF141414"));
        header.setPadding(dp(10), 0, dp(4), 0);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(34));

        mTitleView = new TextView(this);
        mTitleView.setTextColor(Color.parseColor("#FFE0E0E0"));
        mTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mTitleView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mTitleView.setSingleLine(true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(mTitleView, titleLp);
        updateTitle(session);

        header.addView(makeHeaderButton("_", v -> minimizeToBubble()));
        header.addView(makeHeaderButton("□", v -> openFullApp()));
        header.addView(makeHeaderButton("×", v -> stopSelf()));

        header.setOnTouchListener(new DragTouchListener(mParams, () -> mFloatingRoot, false));
        mFloatingRoot.addView(header, headerLp);

        // Live terminal view container + resize corner handle
        FrameLayout body = new FrameLayout(this);
        body.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);

        mTerminalView = new TerminalView(this, null);
        mTerminalView.setBackgroundColor(Color.BLACK);
        mTerminalView.setTextSize(Math.round(mTextSizePx));
        mTerminalView.setTerminalViewClient(new FloatTerminalViewClient());
        mTerminalView.attachSession(session);
        body.addView(mTerminalView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Bottom-right resize handle
        TextView resizeHandle = new TextView(this);
        resizeHandle.setText("◢");
        resizeHandle.setTextColor(Color.parseColor("#88FFFFFF"));
        resizeHandle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        resizeHandle.setGravity(Gravity.BOTTOM | Gravity.END);
        resizeHandle.setPadding(dp(8), dp(8), dp(4), dp(2));
        FrameLayout.LayoutParams handleLp = new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.BOTTOM | Gravity.END);
        resizeHandle.setOnTouchListener(new ResizeTouchListener());
        body.addView(resizeHandle, handleLp);

        mFloatingRoot.addView(body, bodyLp);

        // Minimized floating bubble (">_")
        GradientDrawable bubbleBg = new GradientDrawable();
        bubbleBg.setShape(GradientDrawable.OVAL);
        bubbleBg.setColor(Color.parseColor("#EE101010"));
        bubbleBg.setStroke(dp(1.5f), Color.parseColor("#AAFFFFFF"));

        mBubbleView = new FrameLayout(this);
        mBubbleView.setBackground(bubbleBg);
        TextView bubbleText = new TextView(this);
        bubbleText.setText(">_");
        bubbleText.setTextColor(Color.parseColor("#FF4ADE80"));
        bubbleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        bubbleText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bubbleText.setGravity(Gravity.CENTER);
        mBubbleView.addView(bubbleText, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mBubbleView.setOnTouchListener(new DragTouchListener(mBubbleParams, () -> mBubbleView, true));

        try {
            mWindowManager.addView(mFloatingRoot, mParams);
            mTerminalView.onScreenUpdated();
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to add floating overlay: " + e.getMessage());
            stopSelf();
        }
    }

    private TextView makeHeaderButton(String label, View.OnClickListener listener) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(Color.parseColor("#FFE0E0E0"));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btn.setOnClickListener(listener);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(32), dp(34)));
        return btn;
    }

    private void updateTitle(TerminalSession session) {
        if (mTitleView == null) return;
        String t = session != null && session.mSessionName != null && !session.mSessionName.isEmpty()
            ? session.mSessionName
            : (session != null && session.getTitle() != null && !session.getTitle().isEmpty()
                ? session.getTitle()
                : "Termux Ultra");
        mTitleView.setText(">_ " + t);
    }

    private void setOverlayFocusable(boolean focusable) {
        if (mWindowManager == null || mFloatingRoot == null || mParams == null) return;
        if (mIsFocused == focusable) return;
        mIsFocused = focusable;
        if (focusable) {
            mParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            mParams.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        } else {
            mParams.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            mParams.flags &= ~WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        }
        try {
            mWindowManager.updateViewLayout(mFloatingRoot, mParams);
            if (focusable && mTerminalView != null) {
                mTerminalView.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(mTerminalView, InputMethodManager.SHOW_IMPLICIT);
            }
        } catch (Exception ignored) {}
    }

    private void minimizeToBubble() {
        if (mIsMinimized || mWindowManager == null) return;
        setOverlayFocusable(false);
        mSavedWidth = mParams.width;
        mSavedHeight = mParams.height;
        try {
            mWindowManager.removeView(mFloatingRoot);
            mWindowManager.addView(mBubbleView, mBubbleParams);
            mIsMinimized = true;
        } catch (Exception ignored) {}
    }

    private void expandFromBubble() {
        if (!mIsMinimized || mWindowManager == null) return;
        try {
            mWindowManager.removeView(mBubbleView);
            mParams.width = mSavedWidth;
            mParams.height = mSavedHeight;
            mWindowManager.addView(mFloatingRoot, mParams);
            mIsMinimized = false;
            if (mTerminalView != null) mTerminalView.onScreenUpdated();
        } catch (Exception ignored) {}
    }

    private void openFullApp() {
        Intent i = new Intent(this, TermuxActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (mWindowManager != null) {
            try {
                if (mFloatingRoot != null && mFloatingRoot.getParent() != null) {
                    mWindowManager.removeView(mFloatingRoot);
                }
            } catch (Exception ignored) {}
            try {
                if (mBubbleView != null && mBubbleView.getParent() != null) {
                    mWindowManager.removeView(mBubbleView);
                }
            } catch (Exception ignored) {}
        }
        mTerminalView = null;
        mFloatingRoot = null;
        mBubbleView = null;
        if (sInstance == this) sInstance = null;
    }

    private interface ViewSupplier {
        View get();
    }

    private final class DragTouchListener implements View.OnTouchListener {
        private final WindowManager.LayoutParams mTargetParams;
        private final ViewSupplier mTargetView;
        private final boolean mTapToExpand;
        private int mStartX, mStartY;
        private float mTouchX, mTouchY;
        private boolean mMoved;

        DragTouchListener(WindowManager.LayoutParams params, ViewSupplier view, boolean tapToExpand) {
            mTargetParams = params;
            mTargetView = view;
            mTapToExpand = tapToExpand;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mStartX = mTargetParams.x;
                    mStartY = mTargetParams.y;
                    mTouchX = e.getRawX();
                    mTouchY = e.getRawY();
                    mMoved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getRawX() - mTouchX;
                    float dy = e.getRawY() - mTouchY;
                    if (Math.abs(dx) > dp(4) || Math.abs(dy) > dp(4)) mMoved = true;
                    mTargetParams.x = mStartX + Math.round(dx);
                    mTargetParams.y = mStartY + Math.round(dy);
                    try {
                        View target = mTargetView.get();
                        if (target != null) mWindowManager.updateViewLayout(target, mTargetParams);
                    } catch (Exception ignored) {}
                    return true;
                case MotionEvent.ACTION_UP:
                    if (mTapToExpand && !mMoved) expandFromBubble();
                    return true;
                default:
                    return false;
            }
        }
    }

    private final class ResizeTouchListener implements View.OnTouchListener {
        private int mStartW, mStartH;
        private float mTouchX, mTouchY;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    mStartW = mParams.width;
                    mStartH = mParams.height;
                    mTouchX = e.getRawX();
                    mTouchY = e.getRawY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int newW = mStartW + Math.round(e.getRawX() - mTouchX);
                    int newH = mStartH + Math.round(e.getRawY() - mTouchY);
                    mParams.width = Math.max(dp(220), Math.min(dm.widthPixels - dp(8), newW));
                    mParams.height = Math.max(dp(140), Math.min((int) (dm.heightPixels * 0.85f), newH));
                    try {
                        mWindowManager.updateViewLayout(mFloatingRoot, mParams);
                    } catch (Exception ignored) {}
                    return true;
                default:
                    return false;
            }
        }
    }

    private final class FloatTerminalViewClient implements TerminalViewClient {
        @Override
        public float onScale(float scale) {
            if (scale < 0.9f || scale > 1.1f) {
                boolean inc = scale > 1.f;
                mTextSizePx = Math.max(dp(8), Math.min(dp(22), mTextSizePx + (inc ? 1 : -1)));
                if (mTerminalView != null) mTerminalView.setTextSize(Math.round(mTextSizePx));
                return 1.0f;
            }
            return scale;
        }

        @Override
        public void onSingleTapUp(MotionEvent e) {
            setOverlayFocusable(true);
        }

        @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
        @Override public boolean shouldEnforceCharBasedInput() { return true; }
        @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        @Override public boolean isTerminalViewSelected() { return true; }
        @Override public void copyModeChanged(boolean copyMode) {}
        @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session) { return false; }
        @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
        @Override public boolean onLongPress(MotionEvent event) {
            setOverlayFocusable(false);
            return true;
        }
        @Override public boolean readControlKey() { return false; }
        @Override public boolean readAltKey() { return false; }
        @Override public boolean readShiftKey() { return false; }
        @Override public boolean readFnKey() { return false; }
        @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session) { return false; }
        @Override public void onEmulatorSet() {}
        @Override public void logError(String tag, String message) { Logger.logError(tag, message); }
        @Override public void logWarn(String tag, String message) { Logger.logWarn(tag, message); }
        @Override public void logInfo(String tag, String message) { Logger.logInfo(tag, message); }
        @Override public void logDebug(String tag, String message) { Logger.logDebug(tag, message); }
        @Override public void logVerbose(String tag, String message) { Logger.logVerbose(tag, message); }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { Logger.logStackTraceWithMessage(tag, message, e); }
        @Override public void logStackTrace(String tag, Exception e) { Logger.logStackTrace(tag, e); }
    }
}
