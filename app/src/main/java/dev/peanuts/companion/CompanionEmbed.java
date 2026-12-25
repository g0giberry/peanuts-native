// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.companion;

import android.content.Context;
import android.view.View;

/**
 * Public host wrapper around {@link CompanionPage} for embedding a full-screen companion page
 * inside {@code GameActivity} while casting the game video to an Android TV.
 * Because {@code window} is {@code null}, the embedded page leaves {@code GameActivity}'s window
 * flags and input focus untouched while keeping touch forwarding, haptics, CRT filtering, and
 * {@code Bridge.present()} reference counting intact.
 */
public final class CompanionEmbed {
    private final CompanionPage page;
    private final View view;

    CompanionEmbed(Context context, String gameName) {
        this.page = new CompanionPage(context, null, gameName, false);
        this.view = page.create();
    }

    public View view() {
        return view;
    }

    public void start() {
        page.start();
    }

    public void pause() {
        page.pause();
    }

    public void stop() {
        page.stop();
    }
}
