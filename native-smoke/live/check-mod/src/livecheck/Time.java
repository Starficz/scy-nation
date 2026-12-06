package livecheck;

import com.fs.starfarer.api.Global;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

// test only. speedupToggle stops CampaignState resetting fastForward from the held key.
public final class Time {
    public static float mult = 60f;
    private static VarHandle fastForward = null;

    private Time() {
    }

    public static void fast(boolean on) {
        Global.getSettings().setBoolean("speedupToggle", true);
        Global.getSettings().setFloat("campaignSpeedupMult", on ? mult : 2f);

        Object state = Global.getSector().getCampaignUI();
        try {
            if (fastForward == null) {
                fastForward = MethodHandles.privateLookupIn(state.getClass(), MethodHandles.lookup())
                        .findVarHandle(state.getClass(), "fastForward", boolean.class);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("No fastForward field on " + state.getClass(), e);
        }
        fastForward.set(state, on);
    }
}
