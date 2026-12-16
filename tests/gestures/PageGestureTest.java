// SPDX-License-Identifier: BSD-3-Clause
package com.paras.tailbridge;

import static com.paras.tailbridge.PageGesture.Mode.*;

public final class PageGestureTest {
	private static void check(boolean condition, String name) {
		if (!condition) throw new AssertionError(name);
	}

	public static void main(String[] args) {
		PageGesture g = new PageGesture(8);
		check(g.move(100, 950, true) == NATIVE, "missing down");
		for (int y : new int[]{20, 400, 960, 1500}) {
			g.begin(100, y, true);
			check(g.move(103, y + 5, true) == PENDING, "click jitter");
			check(g.end() == PENDING, "child keeps click");

			g.begin(100, y, true);
			check(g.move(102, y - 12, true) == NATIVE, "up at top");
			check(g.move(100, y + 300, true) == NATIVE, "reversal after up");
			check(g.move(401, y, true) == NATIVE, "scroll cannot become tab swipe");
			g.end();
		}

		g.begin(100, 100, false);
		check(g.move(100, 350, true) == NATIVE, "touch began away from top");
		g.begin(100, 100, true);
		check(g.move(100, 350, false) == NATIVE, "page moved away from top");
		g.begin(100, 100, true);
		check(g.move(112, 113, true) == NATIVE, "diagonal");
		g.begin(100, 100, true);
		check(g.move(101, 238, true) == PULL && g.pull(238) == 65, "refresh threshold");
		check(g.move(400, 100, true) == PULL && g.pull(100) == 0, "pull retract");
		check(g.end() == PULL && g.end() == NATIVE, "cancel only once");
		check(g.move(110, 440, true) == NATIVE, "ignore trailing move");

		for (int sign : new int[]{-1, 1}) {
			g.begin(250, 500, false);
			check(g.move(250 + 30 * sign, 505, false) == SWIPE, "horizontal");
			check(g.move(250 + 100 * sign, 800, true) == SWIPE, "axis stays locked");
			check(g.swipe(250 + 56 * sign, 56) == 0, "short swipe");
			check(g.swipe(250 + 100 * sign, 56) == -sign, "direction");
			g.end();
			check(g.swipe(250 + 100 * sign, 56) == 0, "cancelled swipe");
		}
		System.out.println("PageGesture: PASS");
	}
}
