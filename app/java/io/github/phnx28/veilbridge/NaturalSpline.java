package io.github.phnx28.veilbridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A natural cubic spline for x as a function of strictly increasing y. */
public final class NaturalSpline {
    /** One polynomial leg and its exact cubic Bezier representation. */
    public static final class Leg {
        public final double x0, y0, c1x, c1y, c2x, c2y, x1, y1;
        private final double a, b, c, d;

        private Leg(double x0, double y0, double c1x, double c1y,
                    double c2x, double c2y, double x1, double y1,
                    double a, double b, double c, double d) {
            this.x0 = x0;
            this.y0 = y0;
            this.c1x = c1x;
            this.c1y = c1y;
            this.c2x = c2x;
            this.c2y = c2y;
            this.x1 = x1;
            this.y1 = y1;
            this.a = a;
            this.b = b;
            this.c = c;
            this.d = d;
        }

        public double x(double y) {
            double t = y - y0;
            return a + t * (b + t * (c + t * d));
        }

        public double firstDerivative(double y) {
            double t = y - y0;
            return b + t * (2 * c + 3 * d * t);
        }

        public double secondDerivative(double y) {
            return 2 * c + 6 * d * (y - y0);
        }

        public double bezierX(double u) {
            double v = 1 - u;
            return v * v * v * x0 + 3 * v * v * u * c1x
                    + 3 * v * u * u * c2x + u * u * u * x1;
        }

        public double bezierY(double u) {
            double v = 1 - u;
            return v * v * v * y0 + 3 * v * v * u * c1y
                    + 3 * v * u * u * c2y + u * u * u * y1;
        }
    }

    private final double[] xs;
    private final double[] ys;
    private final double[] second;
    private final List<Leg> legs;

    public NaturalSpline(double[] xs, double[] ys) {
        if (xs == null || ys == null || xs.length != ys.length || xs.length < 2) {
            throw new IllegalArgumentException("xs and ys must have the same length of at least two");
        }
        this.xs = xs.clone();
        this.ys = ys.clone();
        for (int i = 0; i < xs.length; i++) {
            if (Double.isNaN(xs[i]) || Double.isInfinite(xs[i])
                    || Double.isNaN(ys[i]) || Double.isInfinite(ys[i])) {
                throw new IllegalArgumentException("spline points must be finite");
            }
            if (i > 0 && ys[i] <= ys[i - 1]) {
                throw new IllegalArgumentException("ys must be strictly increasing");
            }
        }
        second = naturalSecondDerivatives(this.xs, this.ys);
        ArrayList<Leg> built = new ArrayList<>();
        for (int i = 0; i < xs.length - 1; i++) {
            double h = this.ys[i + 1] - this.ys[i];
            double a = this.xs[i];
            double b = (this.xs[i + 1] - this.xs[i]) / h
                    - h * (2 * second[i] + second[i + 1]) / 6;
            double c = second[i] / 2;
            double d = (second[i + 1] - second[i]) / (6 * h);
            double endSlope = b + 2 * c * h + 3 * d * h * h;
            built.add(new Leg(
                    this.xs[i], this.ys[i],
                    this.xs[i] + b * h / 3, this.ys[i] + h / 3,
                    this.xs[i + 1] - endSlope * h / 3, this.ys[i] + 2 * h / 3,
                    this.xs[i + 1], this.ys[i + 1], a, b, c, d));
        }
        legs = Collections.unmodifiableList(built);
    }

    public static NaturalSpline through(double[] xs, double[] ys) {
        return new NaturalSpline(xs, ys);
    }

    private static double[] naturalSecondDerivatives(double[] xs, double[] ys) {
        int n = xs.length;
        double[] result = new double[n];
        if (n == 2) return result;
        double[] lower = new double[n];
        double[] diagonal = new double[n];
        double[] upper = new double[n];
        double[] rhs = new double[n];
        diagonal[0] = 1;
        diagonal[n - 1] = 1;
        for (int i = 1; i < n - 1; i++) {
            double left = ys[i] - ys[i - 1];
            double right = ys[i + 1] - ys[i];
            lower[i] = left;
            diagonal[i] = 2 * (left + right);
            upper[i] = right;
            rhs[i] = 6 * ((xs[i + 1] - xs[i]) / right
                    - (xs[i] - xs[i - 1]) / left);
        }
        for (int i = 1; i < n; i++) {
            double factor = lower[i] / diagonal[i - 1];
            diagonal[i] -= factor * upper[i - 1];
            rhs[i] -= factor * rhs[i - 1];
        }
        result[n - 1] = rhs[n - 1] / diagonal[n - 1];
        for (int i = n - 2; i >= 0; i--) {
            result[i] = (rhs[i] - upper[i] * result[i + 1]) / diagonal[i];
        }
        return result;
    }

    private Leg legFor(double y) {
        if (y <= ys[0]) return legs.get(0);
        if (y >= ys[ys.length - 1]) return legs.get(legs.size() - 1);
        int low = 0;
        int high = legs.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            Leg leg = legs.get(mid);
            if (y < leg.y0) high = mid - 1;
            else if (y > leg.y1) low = mid + 1;
            else return leg;
        }
        return legs.get(Math.max(0, Math.min(low, legs.size() - 1)));
    }

    public double x(double y) {
        return legFor(y).x(y);
    }

    public double xAt(double y) {
        return x(y);
    }

    public double firstDerivative(double y) {
        return legFor(y).firstDerivative(y);
    }

    public double secondDerivative(double y) {
        return legFor(y).secondDerivative(y);
    }

    public int legCount() {
        return legs.size();
    }

    public Leg leg(int index) {
        return legs.get(index);
    }

    public List<Leg> legs() {
        return legs;
    }
}
