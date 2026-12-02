package btm.m.os4.systemuihook.newnotificationcenter;

import android.content.Context;
import android.graphics.Outline;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import btm.m.os4.systemuihook.FixedGlassFace;
import btm.m.os4.systemuihook.SoftGlassSlot;

/** The shared notification-window renderer draws the sheet behind the wallpaper animation. */
public final class IosShadeGlassView extends FixedGlassFace {
    private float radius;

    public IosShadeGlassView(Context context) {
        super(context, SoftGlassSlot.NOTIFICATION_CENTER);
        setEnabled(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setWillNotDraw(false);
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, getWidth(), getHeight(), radius);
            }
        });
        setVisibility(INVISIBLE);
    }

    public void update(ViewGroup root, float corner, boolean visible) {
        if (visible && root != null) {
            if (radius != corner) { radius = corner; invalidateOutline(); }
            setVisibility(VISIBLE);
        } else reset();
    }

    public void reset() { setVisibility(INVISIBLE); }
}
