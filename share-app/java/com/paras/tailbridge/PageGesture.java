// SPDX-License-Identifier: BSD-3-Clause
package com.paras.tailbridge;

/** One direction decision per pointer stream, in the stationary page host's coordinates. */
final class PageGesture {
	enum Mode { NATIVE, PENDING, PULL, SWIPE }

	private final int slop;
	private float x, y;
	private boolean startedAtTop;
	private Mode mode = Mode.NATIVE;

	PageGesture(int slop) {
		this.slop = slop;
	}

	void begin(float x, float y, boolean atTop) {
		this.x = x;
		this.y = y;
		startedAtTop = atTop;
		mode = Mode.PENDING;
	}

	Mode move(float x, float y, boolean atTop) {
		if (mode != Mode.PENDING) return mode;
		float dx = Math.abs(x - this.x);
		float dy = y - this.y;
		if (Math.max(dx, Math.abs(dy)) <= slop) return mode;
		if (dx > Math.abs(dy) * 1.35f) mode = Mode.SWIPE;
		else if (startedAtTop && atTop && dy > dx * 1.35f) mode = Mode.PULL;
		else mode = Mode.NATIVE; // Up, diagonal, or scrolling back to the top.
		return mode;
	}

	float pull(float y) {
		return Math.max(0f, (y - this.y - slop) * 0.5f);
	}

	int swipe(float x, float threshold) {
		if (mode != Mode.SWIPE || Math.abs(x - this.x) <= threshold) return 0;
		return x < this.x ? 1 : -1;
	}

	Mode end() {
		Mode previous = mode;
		mode = Mode.NATIVE;
		return previous;
	}
}
