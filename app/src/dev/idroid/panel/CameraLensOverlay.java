// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/**
 * Compact, draggable live lens-switcher pill shown while a logical rear camera is streaming.
 * Tapping a chip adjusts CONTROL_ZOOM_RATIO in-session without tearing down the iOS stream.
 */
final class CameraLensOverlay {
    interface Listener {
        void onZoomSelected(float zoomRatio);
    }

    static final class Stop {
        final float zoomRatio;
        final String zoomLabel;
        final String mmLabel;

        Stop(float zoomRatio, String zoomLabel, String mmLabel) {
            this.zoomRatio = zoomRatio;
            this.zoomLabel = zoomLabel;
            this.mmLabel = mmLabel;
        }
    }

    private static final int COLOR_PILL_BG = 0xC414161A;
    private static final int COLOR_PILL_STROKE = 0x38FFFFFF;
    private static final int COLOR_ACTIVE_BG = 0x38FFD60A;
    private static final int COLOR_ACTIVE_ZOOM = 0xFFFFD60A;
    private static final int COLOR_ACTIVE_MM = 0xCCFFD60A;
    private static final int COLOR_INACTIVE_ZOOM = 0xE8FFFFFF;
    private static final int COLOR_INACTIVE_MM = 0x99FFFFFF;

    private final Activity activity;
    private final Listener listener;
    private OverlayView overlay; // UI thread only

    CameraLensOverlay(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
    }

    void show(List<Stop> stops, float activeZoom) {
        if (stops == null || stops.size() < 2) {
            hide();
            return;
        }
        final List<Stop> copy = new ArrayList<>(stops);
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (overlay == null) {
                ViewGroup root = activity.findViewById(android.R.id.content);
                if (root == null) return;
                overlay = new OverlayView(activity, listener);
                int fill = ViewGroup.LayoutParams.MATCH_PARENT;
                root.addView(overlay, fill, fill);
                overlay.requestApplyInsets();
            }
            overlay.setStops(copy, activeZoom);
            overlay.setVisibility(View.VISIBLE);
            overlay.bringToFront();
        });
    }

    void updateActive(float activeZoom) {
        activity.runOnUiThread(() -> {
            if (overlay != null) overlay.setActiveZoom(activeZoom);
        });
    }

    void hide() {
        activity.runOnUiThread(() -> {
            if (overlay != null) overlay.setVisibility(View.GONE);
        });
    }

    void detach() {
        activity.runOnUiThread(() -> {
            if (overlay != null) {
                ViewGroup parent = (ViewGroup) overlay.getParent();
                if (parent != null) parent.removeView(overlay);
                overlay = null;
            }
        });
    }

    private static final class OverlayView extends FrameLayout {
        private final Listener listener;
        private final LinearLayout pill;
        private final List<Chip> chips = new ArrayList<>();
        private final float density;
        private final int slop;
        private final int margin;
        private final int defaultTopOffset;
        private List<Stop> currentStops = new ArrayList<>();
        private float activeZoom = 1.0f;
        private boolean userMoved;
        private int posX, posY;
        private int startX, startY;
        private float downX, downY;
        private boolean tracking, dragging;
        private View pressedChip;

        private static final class Chip {
            final float zoomRatio;
            final LinearLayout container;
            final TextView zoomText;
            final TextView mmText;
            final GradientDrawable bg;

            Chip(float zoomRatio, LinearLayout container, TextView zoomText, TextView mmText, GradientDrawable bg) {
                this.zoomRatio = zoomRatio;
                this.container = container;
                this.zoomText = zoomText;
                this.mmText = mmText;
                this.bg = bg;
            }
        }

        OverlayView(Activity activity, Listener listener) {
            super(activity);
            this.listener = listener;
            density = getResources().getDisplayMetrics().density;
            slop = ViewConfiguration.get(activity).getScaledTouchSlop();
            margin = dp(8);
            defaultTopOffset = dp(56);
            setClipChildren(false);
            setClipToPadding(false);

            pill = new LinearLayout(activity);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            int padH = dp(4), padV = dp(3);
            pill.setPadding(padH, padV, padH, padV);
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setShape(GradientDrawable.RECTANGLE);
            pillBg.setCornerRadius(dp(20));
            pillBg.setColor(COLOR_PILL_BG);
            pillBg.setStroke(Math.max(1, dp(1)), COLOR_PILL_STROKE);
            pill.setBackground(pillBg);
            pill.setElevation(dp(8));
            pill.setOnTouchListener(this::handleTouch);
            addView(pill, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        }

        private int dp(int v) {
            return Math.round(v * density);
        }

        private boolean sameStops(List<Stop> next) {
            if (currentStops.size() != next.size()) return false;
            for (int i = 0; i < next.size(); i++) {
                Stop a = currentStops.get(i), b = next.get(i);
                if (Math.abs(a.zoomRatio - b.zoomRatio) > 0.01f
                        || !a.zoomLabel.equals(b.zoomLabel)
                        || !a.mmLabel.equals(b.mmLabel)) {
                    return false;
                }
            }
            return true;
        }

        void setStops(List<Stop> stops, float zoom) {
            if (!sameStops(stops)) {
                currentStops = new ArrayList<>(stops);
                pill.removeAllViews();
                chips.clear();
                int minW = dp(48);
                int h = dp(38);
                for (int i = 0; i < stops.size(); i++) {
                    Stop s = stops.get(i);
                    LinearLayout chip = new LinearLayout(getContext());
                    chip.setOrientation(LinearLayout.VERTICAL);
                    chip.setGravity(Gravity.CENTER);
                    chip.setMinimumWidth(minW);
                    chip.setPadding(dp(8), dp(2), dp(8), dp(2));
                    GradientDrawable chipBg = new GradientDrawable();
                    chipBg.setShape(GradientDrawable.RECTANGLE);
                    chipBg.setCornerRadius(dp(16));
                    chipBg.setColor(Color.TRANSPARENT);
                    chip.setBackground(chipBg);

                    TextView zoomView = new TextView(getContext());
                    zoomView.setText(s.zoomLabel);
                    zoomView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                    zoomView.setTypeface(Typeface.DEFAULT_BOLD);
                    zoomView.setGravity(Gravity.CENTER);
                    zoomView.setIncludeFontPadding(false);
                    chip.addView(zoomView, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    TextView mmView = null;
                    if (s.mmLabel != null && !s.mmLabel.isEmpty()) {
                        mmView = new TextView(getContext());
                        mmView.setText(s.mmLabel);
                        mmView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
                        mmView.setGravity(Gravity.CENTER);
                        mmView.setIncludeFontPadding(false);
                        LinearLayout.LayoutParams mmLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        mmLp.topMargin = dp(1);
                        chip.addView(mmView, mmLp);
                    }

                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, h);
                    if (i > 0) lp.leftMargin = dp(2);
                    pill.addView(chip, lp);
                    chips.add(new Chip(s.zoomRatio, chip, zoomView, mmView, chipBg));
                }
            }
            setActiveZoom(zoom);
        }

        void setActiveZoom(float zoom) {
            activeZoom = zoom;
            int bestIdx = -1;
            float bestDiff = Float.MAX_VALUE;
            for (int i = 0; i < chips.size(); i++) {
                float diff = Math.abs(chips.get(i).zoomRatio - zoom);
                if (diff < bestDiff) {
                    bestDiff = diff;
                    bestIdx = i;
                }
            }
            for (int i = 0; i < chips.size(); i++) {
                Chip c = chips.get(i);
                boolean active = (i == bestIdx);
                c.bg.setColor(active ? COLOR_ACTIVE_BG : Color.TRANSPARENT);
                c.zoomText.setTextColor(active ? COLOR_ACTIVE_ZOOM : COLOR_INACTIVE_ZOOM);
                if (c.mmText != null) {
                    c.mmText.setTextColor(active ? COLOR_ACTIVE_MM : COLOR_INACTIVE_MM);
                }
            }
        }

        @SuppressWarnings("deprecation")
        @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            int l = insets.getStableInsetLeft(), t = insets.getStableInsetTop();
            int r = insets.getStableInsetRight(), b = insets.getStableInsetBottom();
            DisplayCutout cut = Build.VERSION.SDK_INT >= 28 ? insets.getDisplayCutout() : null;
            if (cut != null) {
                l = Math.max(l, cut.getSafeInsetLeft());
                t = Math.max(t, cut.getSafeInsetTop());
                r = Math.max(r, cut.getSafeInsetRight());
                b = Math.max(b, cut.getSafeInsetBottom());
            }
            setPadding(l + margin, t + margin, r + margin, b + margin);
            return insets;
        }

        private int maxTravelX() {
            return Math.max(0, getWidth() - getPaddingLeft() - getPaddingRight() - pill.getMeasuredWidth());
        }

        private int maxTravelY() {
            return Math.max(0, getHeight() - getPaddingTop() - getPaddingBottom() - pill.getMeasuredHeight());
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int pw = pill.getMeasuredWidth(), ph = pill.getMeasuredHeight();
            int travelX = maxTravelX(), travelY = maxTravelY();
            int x = userMoved ? Math.max(0, Math.min(posX, travelX)) : travelX / 2;
            int y = userMoved ? Math.max(0, Math.min(posY, travelY)) : Math.min(defaultTopOffset, travelY);
            posX = x;
            posY = y;
            int left = getPaddingLeft() + x;
            int top = getPaddingTop() + y;
            pill.layout(left, top, left + pw, top + ph);
        }

        private View findChipAt(float localX) {
            for (Chip c : chips) {
                if (localX >= c.container.getLeft() && localX <= c.container.getRight()) {
                    return c.container;
                }
            }
            return null;
        }

        private boolean handleTouch(View v, MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                tracking = true;
                dragging = false;
                downX = event.getRawX();
                downY = event.getRawY();
                startX = posX;
                startY = posY;
                pressedChip = findChipAt(event.getX());
                return true;
            }
            if (!tracking) return false;
            if (action == MotionEvent.ACTION_MOVE) {
                float dx = event.getRawX() - downX;
                float dy = event.getRawY() - downY;
                if (!dragging && Math.hypot(dx, dy) > slop) {
                    dragging = true;
                    userMoved = true;
                }
                if (dragging) {
                    posX = Math.max(0, Math.min(Math.round(startX + dx), maxTravelX()));
                    posY = Math.max(0, Math.min(Math.round(startY + dy), maxTravelY()));
                    int left = getPaddingLeft() + posX;
                    int top = getPaddingTop() + posY;
                    pill.layout(left, top, left + pill.getMeasuredWidth(), top + pill.getMeasuredHeight());
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                boolean wasDrag = dragging;
                View target = pressedChip;
                tracking = dragging = false;
                pressedChip = null;
                if (!wasDrag && target != null) {
                    for (Chip c : chips) {
                        if (c.container == target) {
                            setActiveZoom(c.zoomRatio);
                            listener.onZoomSelected(c.zoomRatio);
                            break;
                        }
                    }
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                tracking = dragging = false;
                pressedChip = null;
                return true;
            }
            return true;
        }
    }
}
