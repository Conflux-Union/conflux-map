package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;

/** Clockwise bearing at the top of the map. The ground turns in the opposite direction. */
final class ReliefRotation {
    private static final String[] DIRECTIONS = {"north", "east", "south", "west"};
    private static final double SNAP_DEGREES = 2.5;
    private static final long HINT_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
    private long enabledAt;
    private boolean enabled;
    private int facing;
    private double start;
    private double bearing;
    private double cos = 1;
    private double sin;
    private boolean live;

    boolean enabled() { return enabled; }
    float turn() { return (float) -Math.toRadians(bearing); }
    int degrees() { return (int) Math.round(bearing) % 360; }

    void setEnabled(boolean enabled) {
        live = false;
        this.enabled = enabled;
        if (enabled) enabledAt = System.nanoTime();
        facing = 0;
        setBearing(0);
    }

    void step(int direction, boolean relief) {
        if (!enabled) setEnabled(true);
        setBearing(bearing + 90 * direction);
        if (relief) commitFacing();
    }

    void begin() { start = bearing; }

    void drag(double deltaX, int width) {
        if (!enabled || width <= 0 || !Double.isFinite(deltaX)) return;
        double raw = start + deltaX * 360.0 / width;
        double cardinal = 90 * Math.rint(raw / 90);
        setBearing(Math.abs(raw - cardinal) <= SNAP_DEGREES ? cardinal : raw);
    }

    // A new Diorama facing invalidates the bake. Commit only on release at a cardinal.
    void commitFacing() {
        if (bearing % 90 == 0) {
            facing = (int)(bearing / 90);
            setBearing(bearing);
        }
    }

    int facing() { return facing; }
    float groundTurn() { return (float)Math.toRadians(90 * facing - bearing); }
    float angle() { return (float)-bearing; }
    int span(int width, int height) {
        return (int)Math.ceil(Math.abs(width * cos) + Math.abs(height * sin) - 1e-9);
    }

    void liveProjection(boolean active) { live = active; }
    boolean liveProjection() { return live; }

    private double cardinalX(double dx, double dz) {
        return switch (facing) { case 1 -> dz; case 2 -> -dx; case 3 -> -dz; default -> dx; };
    }
    private double cardinalZ(double dx, double dz) {
        return switch (facing) { case 1 -> -dx; case 2 -> -dz; case 3 -> dx; default -> dz; };
    }

    double across(double dx, double dz) {
        return live ? x(cardinalX(dx,dz),cardinalZ(dx,dz)) : cardinalX(dx,dz);
    }
    double along(double dx, double dz) {
        return live ? y(cardinalX(dx,dz),cardinalZ(dx,dz)) : cardinalZ(dx,dz);
    }
    double projectedX(double dx, double dy) { return live ? dx : x(dx,dy); }
    double projectedY(double dx, double dy) { return live ? dy : y(dx,dy); }

    double worldX(double dx, double dy, double tilt) {
        double u = unrotateX(dx, live ? dy / tilt : dy);
        double z = live ? unrotateY(dx, dy / tilt) : unrotateY(dx, dy) / tilt;
        return cardinalX(u, -z);
    }
    double worldZ(double dx, double dy, double tilt) {
        double u = unrotateX(dx, live ? dy / tilt : dy);
        double z = live ? unrotateY(dx, dy / tilt) : unrotateY(dx, dy) / tilt;
        return cardinalZ(-u, z);
    }

    private void setBearing(double degrees) {
        bearing = (degrees % 360 + 360) % 360;
        double radians = Math.toRadians(90 * facing - bearing);
        cos = Math.cos(radians);
        sin = Math.sin(radians);
    }

    double x(double dx, double dy) { return cos * dx - sin * dy; }
    double y(double dx, double dy) { return sin * dx + cos * dy; }
    double unrotateX(double dx, double dy) { return cos * dx + sin * dy; }
    double unrotateY(double dx, double dy) { return cos * dy - sin * dx; }

    // Mouse focus can outlive a right click. Only actual pointer hover extends the hint.
    boolean hintVisible(boolean hovered) {
        return hovered || enabled && System.nanoTime() - enabledAt < HINT_NANOS;
    }

    void draw(GuiDraw draw, FullscreenMapScreen screen, boolean hovered) {
        if (!enabled && !hovered) return;
        var font = screen.font();
        int cx = screen.width / 2, radius = 32, cy = FullscreenMapScreen.MARGIN + radius;
        if (!screen.showingRelief()) cy += FullscreenMapScreen.CONTROL_SIZE + FullscreenMapScreen.CONTROL_GAP;
        var matrices = draw.matrices();
        if (hintVisible(hovered)) {
            String instruction = Texts.translatable(enabled ? "confluxmap.map.relief.rotate_hint"
                : "confluxmap.map.relief.rotate").getString();
            int half = font.getWidth(instruction) / 2;
            int top = enabled ? cy + radius + 4 : cy - radius;
            draw.fill(cx-half-6, top, cx+half+6, top+16, 0xDD101118);
            draw.fill(cx-half-6, top, cx-half-4, top+16, 0xFF66CCFF);
            draw.drawTextWithShadow(font, instruction, cx-half, top+4, 0xFFF3F9FF);
        }
        if (!enabled) return;
        GuiShapes.drawRing(matrices, cx, cy, radius, radius, 0xC0101118);
        GuiShapes.drawRing(matrices, cx, cy, radius, 1, 0xC0FFFFFF);
        GuiShapes.fillTriangle(matrices, cx - 3, cy - radius, cx + 3, cy - radius, cx, cy - radius + 4, 0xFFFFE066);
        for (int i = 0; i < DIRECTIONS.length; i++) {
            double angle = turn() + i * Math.PI / 2;
            String label = Texts.translatable("confluxmap.map.relief." + DIRECTIONS[i]).getString();
            float x = cx + (float)Math.sin(angle) * (radius - 10);
            float y = cy - (float)Math.cos(angle) * (radius - 10);
            draw.drawTextWithShadow(font, label, x - font.getWidth(label) / 2f, y - 4, i == 0 ? 0xFFFF6868 : 0xFFFFFFFF);
        }
        String label = degrees() + "°";
        draw.drawTextWithShadow(font, label, cx - font.getWidth(label) / 2f, cy - 4, 0xFFFFE066);
    }
}
