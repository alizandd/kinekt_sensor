package com.milo.motion;

import java.util.Random;

/** Game state without any Android dependency (unit-testable). Same rules as game/world.py. */
public final class World {
    public static final double CAT_R = 38, STAR_R = 34, HUD_TOP = 110;
    public final double w, h;
    public double x, y;
    public int score = 0;
    public double starX, starY;
    public boolean moving = false;
    public double catScale = 1;        // Milo grows as he collects stars (Milo Stars)
    private final Random rng;

    public World(double w, double h, long seed) {
        this.w = w;
        this.h = h;
        this.rng = new Random(seed);
        x = w / 2;
        y = h / 2;
        starX = w * 0.2;
        starY = h * 0.3;
    }

    /** Move by velocity (px/s) for dt seconds. Returns true if a star was collected. */
    public boolean step(double vx, double vy, double dt) {
        dt = Math.max(0, Math.min(dt, 0.1));
        double r = CAT_R * catScale;
        double nx = Math.min(Math.max(x + vx * dt, r), w - r);
        double ny = Math.min(Math.max(y + vy * dt, HUD_TOP + (catScale - 1) * 60), h - r);
        moving = nx != x || ny != y;
        x = nx;
        y = ny;
        if (Math.hypot(x - starX, y - starY) < r + STAR_R - 10) {
            score++;
            newStar();
            return true;
        }
        return false;
    }

    public void newStar() {
        for (int i = 0; i < 200; i++) {
            double sx = 80 + rng.nextDouble() * (w - 160);
            double sy = HUD_TOP + 40 + rng.nextDouble() * (h - HUD_TOP - 120);
            if (Math.hypot(sx - x, sy - y) > 260) {
                starX = sx;
                starY = sy;
                return;
            }
        }
        starX = w - x;
        starY = h - y;
    }
}
