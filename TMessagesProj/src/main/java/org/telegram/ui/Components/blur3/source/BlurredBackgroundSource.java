package org.telegram.ui.Components.blur3.source;

import android.graphics.Canvas;

import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.utils.glass.source.GlassSource;

// The glass layer introduced in 13.2 takes a GlassSource wherever a blurred background used to go;
// the contracts are the same draw() so the older sources satisfy both.
public interface BlurredBackgroundSource extends GlassSource {
    BlurredBackgroundDrawable createDrawable();

    void draw(Canvas canvas, float left, float top, float right, float bottom);


    default void dispatchOnDrawablesRelativePositionChange() {}
}
