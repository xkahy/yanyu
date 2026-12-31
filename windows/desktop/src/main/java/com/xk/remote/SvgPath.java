package com.xk.remote;

import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal SVG path-data parser (M/L/H/V/C/S/Q/T/A/Z, absolute and relative) for the line icons. */
final class SvgPath {
    private SvgPath() {}

    private static final Pattern TOKEN = Pattern.compile(
        "[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\\d*\\.\\d+|\\d+\\.?)(?:[eE][-+]?\\d+)?");

    static Path2D.Double parse(String d) {
        Path2D.Double p = new Path2D.Double();
        List<String> t = new ArrayList<>();
        Matcher m = TOKEN.matcher(d);
        while (m.find()) t.add(m.group());
        double cx = 0, cy = 0, sx = 0, sy = 0;
        double lastCx = 0, lastCy = 0, lastQx = 0, lastQy = 0;
        int i = 0;
        char cmd = 0, prev = 0;
        boolean prevCubic = false, prevQuad = false;
        while (i < t.size()) {
            String tok = t.get(i);
            char ch = tok.charAt(0);
            if (Character.isLetter(ch)) {
                cmd = ch;
                i++;
                if (cmd == 'Z' || cmd == 'z') {
                    p.closePath();
                    cx = sx; cy = sy;
                    prev = cmd; prevCubic = false; prevQuad = false;
                    continue;
                }
            }
            boolean rel = Character.isLowerCase(cmd);
            char c = Character.toUpperCase(cmd);
            switch (c) {
                case 'M': {
                    if (i + 1 >= t.size()) { i = t.size(); break; }
                    double x = num(t, i++), y = num(t, i++);
                    if (rel) { x += cx; y += cy; }
                    p.moveTo(x, y);
                    cx = sx = x; cy = sy = y;
                    // Subsequent coordinate pairs are implicit lineto commands.
                    cmd = rel ? 'l' : 'L';
                    prev = 'M'; prevCubic = false; prevQuad = false;
                    break;
                }
                case 'L': {
                    if (i + 1 >= t.size()) { i = t.size(); break; }
                    double x = num(t, i++), y = num(t, i++);
                    if (rel) { x += cx; y += cy; }
                    p.lineTo(x, y); cx = x; cy = y;
                    prev = c; prevCubic = false; prevQuad = false;
                    break;
                }
                case 'H': {
                    if (i >= t.size()) { i = t.size(); break; }
                    double x = num(t, i++);
                    if (rel) x += cx;
                    p.lineTo(x, cy); cx = x;
                    prev = c; prevCubic = false; prevQuad = false;
                    break;
                }
                case 'V': {
                    if (i >= t.size()) { i = t.size(); break; }
                    double y = num(t, i++);
                    if (rel) y += cy;
                    p.lineTo(cx, y); cy = y;
                    prev = c; prevCubic = false; prevQuad = false;
                    break;
                }
                case 'C': {
                    if (i + 5 >= t.size()) { i = t.size(); break; }
                    double x1 = num(t, i++), y1 = num(t, i++), x2 = num(t, i++), y2 = num(t, i++), x = num(t, i++), y = num(t, i++);
                    if (rel) { x1 += cx; y1 += cy; x2 += cx; y2 += cy; x += cx; y += cy; }
                    p.curveTo(x1, y1, x2, y2, x, y);
                    lastCx = x2; lastCy = y2; cx = x; cy = y;
                    prev = 'C'; prevCubic = true; prevQuad = false;
                    break;
                }
                case 'S': {
                    if (i + 3 >= t.size()) { i = t.size(); break; }
                    double x2 = num(t, i++), y2 = num(t, i++), x = num(t, i++), y = num(t, i++);
                    double x1 = prevCubic ? 2 * cx - lastCx : cx;
                    double y1 = prevCubic ? 2 * cy - lastCy : cy;
                    if (rel) { x2 += cx; y2 += cy; x += cx; y += cy; }
                    p.curveTo(x1, y1, x2, y2, x, y);
                    lastCx = x2; lastCy = y2; cx = x; cy = y;
                    prev = 'S'; prevCubic = true; prevQuad = false;
                    break;
                }
                case 'Q': {
                    if (i + 3 >= t.size()) { i = t.size(); break; }
                    double x1 = num(t, i++), y1 = num(t, i++), x = num(t, i++), y = num(t, i++);
                    if (rel) { x1 += cx; y1 += cy; x += cx; y += cy; }
                    p.quadTo(x1, y1, x, y);
                    lastQx = x1; lastQy = y1; cx = x; cy = y;
                    prev = 'Q'; prevCubic = false; prevQuad = true;
                    break;
                }
                case 'T': {
                    if (i + 1 >= t.size()) { i = t.size(); break; }
                    double x = num(t, i++), y = num(t, i++);
                    double x1 = prevQuad ? 2 * cx - lastQx : cx;
                    double y1 = prevQuad ? 2 * cy - lastQy : cy;
                    if (rel) { x += cx; y += cy; }
                    p.quadTo(x1, y1, x, y);
                    lastQx = x1; lastQy = y1; cx = x; cy = y;
                    prev = 'T'; prevCubic = false; prevQuad = true;
                    break;
                }
                case 'A': {
                    if (i + 6 >= t.size()) { i = t.size(); break; }
                    double rx = num(t, i++), ry = num(t, i++), rot = num(t, i++);
                    boolean large = num(t, i++) != 0, sweep = num(t, i++) != 0;
                    double x = num(t, i++), y = num(t, i++);
                    if (rel) { x += cx; y += cy; }
                    arc(p, cx, cy, rx, ry, rot, large, sweep, x, y);
                    cx = x; cy = y;
                    prev = 'A'; prevCubic = false; prevQuad = false;
                    break;
                }
                default:
                    i = t.size();
                    break;
            }
        }
        return p;
    }

    private static double num(List<String> t, int i) {
        try { return Double.parseDouble(t.get(i)); } catch (Exception e) { return 0; }
    }

    /** Endpoint -> center parameterization, approximated with cubic Bezier segments. */
    private static void arc(Path2D.Double p, double x1, double y1, double rx, double ry,
                            double angleDeg, boolean largeArc, boolean sweep, double x2, double y2) {
        if (rx == 0 || ry == 0 || (x1 == x2 && y1 == y2)) {
            if (x1 != x2 || y1 != y2) p.lineTo(x2, y2);
            return;
        }
        rx = Math.abs(rx); ry = Math.abs(ry);
        double phi = Math.toRadians(angleDeg % 360.0);
        double cosPhi = Math.cos(phi), sinPhi = Math.sin(phi);
        double dx = (x1 - x2) / 2.0, dy = (y1 - y2) / 2.0;
        double xp = cosPhi * dx + sinPhi * dy;
        double yp = -sinPhi * dx + cosPhi * dy;
        double lambda = xp * xp / (rx * rx) + yp * yp / (ry * ry);
        if (lambda > 1) {
            double s = Math.sqrt(lambda);
            rx *= s; ry *= s;
        }
        double sign = (largeArc == sweep) ? -1 : 1;
        double num = rx * rx * ry * ry - rx * rx * yp * yp - ry * ry * xp * xp;
        double den = rx * rx * yp * yp + ry * ry * xp * xp;
        double coef = sign * Math.sqrt(Math.max(0, num / (den == 0 ? 1e-12 : den)));
        double cxp = coef * (rx * yp / ry);
        double cyp = coef * (-ry * xp / rx);
        double cx = cosPhi * cxp - sinPhi * cyp + (x1 + x2) / 2.0;
        double cy = sinPhi * cxp + cosPhi * cyp + (y1 + y2) / 2.0;
        double ux = (xp - cxp) / rx, uy = (yp - cyp) / ry;
        double vx = (-xp - cxp) / rx, vy = (-yp - cyp) / ry;
        double theta1 = Math.atan2(uy, ux);
        double dTheta = Math.atan2(ux * vy - uy * vx, ux * vx + uy * vy);
        if (!sweep && dTheta > 0) dTheta -= 2 * Math.PI;
        if (sweep && dTheta < 0) dTheta += 2 * Math.PI;
        int segments = (int) Math.ceil(Math.abs(dTheta) / (Math.PI / 2));
        double delta = dTheta / segments;
        double k = 4.0 / 3.0 * Math.tan(delta / 4.0);
        for (int s = 0; s < segments; s++) {
            double a1 = theta1 + s * delta, a2 = a1 + delta;
            double c1 = Math.cos(a1), s1 = Math.sin(a1), c2 = Math.cos(a2), s2 = Math.sin(a2);
            double e1x = cx + rx * cosPhi * c1 - ry * sinPhi * s1;
            double e1y = cy + rx * sinPhi * c1 + ry * cosPhi * s1;
            double e2x = cx + rx * cosPhi * c2 - ry * sinPhi * s2;
            double e2y = cy + rx * sinPhi * c2 + ry * cosPhi * s2;
            double d1x = -rx * cosPhi * s1 - ry * sinPhi * c1;
            double d1y = -rx * sinPhi * s1 + ry * cosPhi * c1;
            double d2x = -rx * cosPhi * s2 - ry * sinPhi * c2;
            double d2y = -rx * sinPhi * s2 + ry * cosPhi * c2;
            p.curveTo(e1x + k * d1x, e1y + k * d1y, e2x - k * d2x, e2y - k * d2y, e2x, e2y);
        }
    }
}
