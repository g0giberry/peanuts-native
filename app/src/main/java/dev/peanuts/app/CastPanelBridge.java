// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.app;

import android.app.Activity;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import dev.peanuts.cast.CastHandheldOverlay;
import dev.peanuts.cast.CastPanelView;
import dev.peanuts.cast.CastPolicy;
import dev.peanuts.companion.Companion;

import java.util.function.Consumer;

/**
 * Package-private bridge wiring {@link SidePanel} and {@link GameActivity} into
 * {@link CastPanelView} without exposing launcher internals outside {@code dev.peanuts.app}.
 */
final class CastPanelBridge {
    private CastPanelBridge() {}

    static void attach(SidePanel panel, Activity act, LinearLayout box) {
        if (!(act instanceof GameActivity)) return;
        GameActivity game = (GameActivity) act;
        CastPanelView view = new CastPanelView(act, new CastPanelView.Host() {
            @Override public boolean isCasting() { return game.isCasting(); }
            @Override public boolean isConnecting() { return game.isCastConnecting(); }
            @Override public String connectingTarget() { return game.castConnectingTarget(); }
            @Override public String targetLabel() { return game.castTargetName(); }
            @Override public String statsSummary() { return game.castStatsSummary(); }
            @Override public String poorQualityNote() { return game.castPoorQualityNote(); }
            @Override public CastHandheldOverlay.Mode handheldMode() { return game.castHandheldMode(); }
            @Override public boolean companionAvailable() { return Companion.hasCompanion(game); }
            @Override public boolean canAutoDocked() { return game.canAutoDocked(); }
            @Override public boolean isHandheldModeNow() { return game.isHandheldModeNow(); }
            @Override public void onAutoDockedChanged(boolean enabled) { game.onCastAutoDockedChanged(enabled); }
            @Override public boolean isPrivateAudioConnected() { return game.isPrivateAudioConnected(); }
            @Override public boolean isOn24GhzWifi() { return game.isCastOn24GhzWifi(); }
            @Override public void onAudioRouteChanged(CastPolicy.AudioRoute route) { game.onCastAudioRouteChanged(route); }
            @Override public void runConnectionTest(String host, int controlPort, String targetName, Consumer<String> onDone) {
                game.runCastConnectionTest(host, controlPort, targetName, onDone);
            }
            @Override public void exportDiagnostics(String host, int controlPort, String targetName, boolean share) {
                game.exportCastDiagnostics(host, controlPort, targetName, share);
            }
            @Override public void startCast(String host, int videoPort, int controlPort, int audioPort,
                                            String displayName, String serviceName, int bitrateMbps, int tvHeight) {
                game.startTvCast(host, videoPort, controlPort, audioPort, displayName, serviceName, false, bitrateMbps, tvHeight);
            }
            @Override public void stopCast() { game.stopTvCast(false); }
            @Override public void setHandheldMode(CastHandheldOverlay.Mode mode) { game.setCastHandheldMode(mode); }
            @Override public void requestIdr() { game.requestCastIdr(); }
            @Override public int activeBitrateMbps() { return game.castBitrateMbps(); }
            @Override public boolean isAuto720p() { return game.isCastAuto720p(); }
            @Override public void setBitrateMbps(int bitrateMbps) { game.setCastBitrateMbps(bitrateMbps); }
            @Override public void closePanel() { panel.close(); }
            @Override public float textScale() { return PanelLook.textScale(Prefs.panelText(act)); }
            @Override public int rowPx() { return PanelLook.rowPx(Prefs.panelSize(act), act.getResources().getDisplayMetrics().density); }
            @Override public int rowsWidth() { return SidePanel.rowsWidth(act, box); }
            @Override public void setStateListener(Runnable onChange) { game.setCastPanelListener(onChange); }
        });
        box.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }
}
