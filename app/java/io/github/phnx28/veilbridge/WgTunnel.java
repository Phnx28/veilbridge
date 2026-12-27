package io.github.phnx28.veilbridge;

import com.wireguard.android.backend.Tunnel;

/** Minimal Tunnel implementation for the embedded WireGuard backend. */
final class WgTunnel implements Tunnel {
    static final String NAME = "hss-aether";
    private volatile Tunnel.State state = Tunnel.State.DOWN;
    volatile Runnable onDown;

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public void onStateChange(Tunnel.State newState) {
        state = newState;
        if (newState == Tunnel.State.DOWN) {
            Runnable r = onDown;
            if (r != null) r.run();
        }
    }

    Tunnel.State state() {
        return state;
    }
}
