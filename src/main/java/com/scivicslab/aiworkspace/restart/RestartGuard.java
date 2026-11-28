package com.scivicslab.aiworkspace.restart;

import java.util.HashSet;
import java.util.Set;

/**
 * Which tools are being restarted now, so that a second request for one of them is refused, not run alongside.
 *
 * <p>A plain object with no knowledge of threads. One actor owns it, so "is it being restarted, and if not,
 * mark it" is one message and two requests cannot both win ({@code ActorBasedState_260907_oo01}).</p>
 */
public final class RestartGuard {

    private final Set<String> restarting = new HashSet<>();

    /** @return true when {@code tool} was not being restarted and now is; false when it already was */
    public boolean begin(String tool) {
        return restarting.add(tool);
    }

    /** Records that the restart of {@code tool} is over, whatever its outcome. */
    public void end(String tool) {
        restarting.remove(tool);
    }
}
