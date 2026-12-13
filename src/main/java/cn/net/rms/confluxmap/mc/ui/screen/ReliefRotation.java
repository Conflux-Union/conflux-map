package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;

/** Clockwise bearing at the top of the map. The ground turns in the opposite direction. */
final class ReliefRotation {
    private static final String[] DIRECTIONS = {"north", "east", "south", "west"};
    private boolean enabled;
    private double start;
    private double bearing;
    private double cos = 1;
    private double sin;

    boolean enabled() { return enabled; }
    float turn() { return (float) -Math.toRadians(bearing); }
    int degrees() { return (int) Math.round(bearing) % 360; }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
        setBearing(0);
    }

    void begin() { start = bearing; }

    void drag(double deltaX, int width) {
        if (enabled && width > 0 && Double.isFinite(deltaX)) setBearing(start + deltaX * 360.0 / width);
    }

    private void setBearing(double degrees) {
        bearing = (degrees % 360 + 360) % 360;
        cos = Math.cos(turn());
        sin = Math.sin(turn());
    }

    double x(double dx, double dy) { return cos * dx - sin * dy; }
    double y(double dx, double dy) { return sin * dx + cos * dy; }
    double unrotateX(double dx, double dy) { return cos * dx + sin * dy; }
    double unrotateY(double dx, double dy) { return cos * dy - sin * dx; }

    void draw(GuiDraw draw, FullscreenMapScreen screen) {
        if (!enabled) return;
        var font = screen.font();
        int cx = screen.width / 2, radius = 32, cy = FullscreenMapScreen.MARGIN + radius;
        var matrices = draw.matrices();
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
