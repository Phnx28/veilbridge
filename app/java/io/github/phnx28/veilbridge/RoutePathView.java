package io.github.phnx28.veilbridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/** Draws the continuous route connector behind the four stop rows. */
public final class RoutePathView extends View {
    private final Paint connector = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path legPath = new Path();
    private final View[] stops = new View[4];
    private final int[] legColors = new int[3];
    private final int[] ownLocation = new int[2];
    private final int[] stopLocation = new int[2];
    private final double[] lastXs = new double[4];
    private final double[] lastYs = new double[4];
    private NaturalSpline cachedSpline;
    private boolean hasCachedCoords;

    public RoutePathView(Context context) {
        super(context);
        init();
    }

    public RoutePathView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public RoutePathView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        connector.setStyle(Paint.Style.STROKE);
        connector.setStrokeWidth(dp(3));
        connector.setStrokeCap(Paint.Cap.ROUND);
        connector.setStrokeJoin(Paint.Join.ROUND);
        legColors[0] = getContext().getColor(R.color.accent);
        legColors[1] = getContext().getColor(R.color.connecting);
        legColors[2] = getContext().getColor(R.color.rail_idle);
    }

    public void setStops(View device, View bridge, View hss, View exit) {
        stops[0] = device;
        stops[1] = bridge;
        stops[2] = hss;
        stops[3] = exit;
        cachedSpline = null;
        hasCachedCoords = false;
        invalidate();
    }

    public void setLegColors(int first, int second, int third) {
        legColors[0] = first;
        legColors[1] = second;
        legColors[2] = third;
        invalidate();
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (changed) {
            cachedSpline = null;
            hasCachedCoords = false;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = getDefaultSize(getSuggestedMinimumWidth(), widthMeasureSpec);
        int height = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                ? MeasureSpec.getSize(heightMeasureSpec)
                : resolveSize(getSuggestedMinimumHeight(), heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        NaturalSpline spline = currentSpline();
        if (spline == null) return;
        for (int i = 0; i < spline.legCount(); i++) {
            NaturalSpline.Leg leg = spline.leg(i);
            legPath.rewind();
            legPath.moveTo((float) leg.x0, (float) leg.y0);
            legPath.cubicTo((float) leg.c1x, (float) leg.c1y,
                    (float) leg.c2x, (float) leg.c2y,
                    (float) leg.x1, (float) leg.y1);
            connector.setColor(legColors[i]);
            canvas.drawPath(legPath, connector);
        }
    }

    private NaturalSpline currentSpline() {
        if (getWidth() == 0 || getHeight() == 0 || stops[0] == null) return null;
        getLocationInWindow(ownLocation);
        double[] xs = new double[stops.length];
        double[] ys = new double[stops.length];
        boolean unchanged = hasCachedCoords && cachedSpline != null;
        for (int i = 0; i < stops.length; i++) {
            View stop = stops[i];
            if (stop == null || stop.getWidth() == 0 || stop.getHeight() == 0) return null;
            stop.getLocationInWindow(stopLocation);
            xs[i] = stopLocation[0] + stop.getWidth() / 2.0 - ownLocation[0];
            ys[i] = stopLocation[1] + stop.getHeight() / 2.0 - ownLocation[1];
            if (i > 0 && ys[i] <= ys[i - 1]) return null;
            if (unchanged && (xs[i] != lastXs[i] || ys[i] != lastYs[i])) unchanged = false;
        }
        if (unchanged) return cachedSpline;
        System.arraycopy(xs, 0, lastXs, 0, stops.length);
        System.arraycopy(ys, 0, lastYs, 0, stops.length);
        hasCachedCoords = true;
        cachedSpline = new NaturalSpline(xs, ys);
        return cachedSpline;
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
