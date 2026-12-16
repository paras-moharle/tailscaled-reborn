// SPDX-License-Identifier: BSD-3-Clause
package com.paras.tailbridge;

import android.content.Context;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ScrollView;

/** Observe DOWN before any clickable descendant, including a switch, can consume it. */
public final class PageHost extends FrameLayout {
	private final PageGesture gesture;
	private ScrollView page;
	private MainActivity activity;
	private boolean armed;
	private final int trigger;

	public PageHost(Context context, AttributeSet attrs) {
		super(context, attrs);
		gesture = new PageGesture(ViewConfiguration.get(context).getScaledTouchSlop());
		trigger = Ui.dp(context, 64);
	}

	void bind(MainActivity activity, ScrollView page) {
		if (this.page != page) cancelGesture();
		this.activity = activity;
		this.page = page;
	}

	private void cancelGesture() {
		if (gesture.end() == PageGesture.Mode.PULL) activity.finishPull(page, false);
		armed = false;
	}

	@Override public boolean onInterceptTouchEvent(MotionEvent event) {
		if (page == null) return false;
		switch (event.getActionMasked()) {
			case MotionEvent.ACTION_DOWN:
				cancelGesture();
				gesture.begin(event.getX(), event.getY(), !page.canScrollVertically(-1));
				break;
			case MotionEvent.ACTION_MOVE:
				if (event.getPointerCount() != 1) {
					cancelGesture();
					break;
				}
				PageGesture.Mode mode = gesture.move(event.getX(), event.getY(),
						!page.canScrollVertically(-1));
				// The intercepting MOVE only cancels the child. Draw this first frame here.
				if (mode == PageGesture.Mode.PULL) updatePull(event.getY());
				return mode == PageGesture.Mode.PULL || mode == PageGesture.Mode.SWIPE;
			default:
				cancelGesture();
		}
		return false;
	}

	private void updatePull(float y) {
		float distance = gesture.pull(y);
		if (distance > trigger && !armed) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
		armed = distance > trigger;
		activity.drawPull(page, distance, trigger);
	}

	@Override public boolean onTouchEvent(MotionEvent event) {
		if (page == null) return false;
		if (event.getPointerCount() != 1 || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
			cancelGesture();
			return true;
		}
		if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
			if (gesture.move(event.getX(), event.getY(), !page.canScrollVertically(-1)) == PageGesture.Mode.PULL)
				updatePull(event.getY());
		} else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
			float threshold = Math.max(Ui.dp(getContext(), 56), getWidth() * 0.18f);
			int direction = gesture.swipe(event.getX(), threshold);
			boolean refresh = armed && gesture.pull(event.getY()) > trigger;
			if (gesture.end() == PageGesture.Mode.PULL) {
				activity.finishPull(page, refresh);
				armed = false;
			} else if (direction != 0) {
				activity.swipeTab(direction);
			}
		}
		return true;
	}
}
