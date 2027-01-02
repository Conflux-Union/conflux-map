package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.OverlayApi.Point2D;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java Earcut polygon triangulator with hole bridging and optional Morton Z-order
 * spatial indexing for fast O(n log n) triangulation of complex polygons (hundreds to
 * thousands of vertices).
 *
 * <p>Precomputes triangle indices, cleaned ring polylines, world-space AABB, and a
 * guaranteed-interior label anchor (centroid of the largest triangle) at publish time so
 * the render thread never re-triangulates per frame.
 */
final class PolygonTriangulator {
    record Triangulation(
        double[] verticesXZ,
        int[] triangleIndices,
        double[][] ringsXZ,
        double minX,
        double minZ,
        double maxX,
        double maxZ,
        double labelX,
        double labelZ
    ) {
    }

    private static final class Node {
        final int i;
        final double x;
        final double y;
        Node prev;
        Node next;
        int z;
        Node prevZ;
        Node nextZ;
        boolean steiner;

        Node(final int i, final double x, final double y) {
            this.i = i;
            this.x = x;
            this.y = y;
        }
    }

    private PolygonTriangulator() {
    }

    /**
     * Triangulates {@code outerRing} with optional {@code holes}. Returns {@code null} when
     * {@code outerRing} has fewer than 3 finite distinct vertices.
     */
    static Triangulation triangulate(
        final List<Point2D> outerRing,
        final List<List<Point2D>> holes
    ) {
        final double[] cleanedOuter = cleanRing(outerRing);
        if (cleanedOuter == null) {
            return null;
        }

        final List<double[]> validHoles = new ArrayList<>();
        if (holes != null) {
            for (final List<Point2D> hole : holes) {
                final double[] cleanedHole = cleanRing(hole);
                if (cleanedHole != null) {
                    validHoles.add(cleanedHole);
                }
            }
        }

        int totalCoords = cleanedOuter.length;
        for (final double[] hole : validHoles) {
            totalCoords += hole.length;
        }
        final double[] flat = new double[totalCoords];
        System.arraycopy(cleanedOuter, 0, flat, 0, cleanedOuter.length);
        final int[] holeIndices = new int[validHoles.size()];
        int offset = cleanedOuter.length;
        for (int h = 0; h < validHoles.size(); h++) {
            holeIndices[h] = offset / 2;
            final double[] hole = validHoles.get(h);
            System.arraycopy(hole, 0, flat, offset, hole.length);
            offset += hole.length;
        }

        double minX = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < cleanedOuter.length; i += 2) {
            final double x = cleanedOuter[i];
            final double z = cleanedOuter[i + 1];
            if (x < minX) minX = x;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (z > maxZ) maxZ = z;
        }

        final double[][] rings = new double[1 + validHoles.size()][];
        rings[0] = cleanedOuter;
        for (int h = 0; h < validHoles.size(); h++) {
            rings[1 + h] = validHoles.get(h);
        }

        final int[] triangles = earcut(flat, holeIndices, minX, minZ, maxX, maxZ);

        // Anchor the optional label inside the largest triangle so concave shapes and
        // ring-with-hole donuts place the label on solid fill rather than inside a hole.
        double labelX = (minX + maxX) * 0.5;
        double labelZ = (minZ + maxZ) * 0.5;
        double bestArea = -1.0;
        for (int t = 0; t + 2 < triangles.length; t += 3) {
            final int i0 = triangles[t] * 2;
            final int i1 = triangles[t + 1] * 2;
            final int i2 = triangles[t + 2] * 2;
            final double x0 = flat[i0];
            final double z0 = flat[i0 + 1];
            final double x1 = flat[i1];
            final double z1 = flat[i1 + 1];
            final double x2 = flat[i2];
            final double z2 = flat[i2 + 1];
            final double area = Math.abs((x1 - x0) * (z2 - z0) - (x2 - x0) * (z1 - z0));
            if (area > bestArea) {
                bestArea = area;
                labelX = (x0 + x1 + x2) / 3.0;
                labelZ = (z0 + z1 + z2) / 3.0;
            }
        }

        return new Triangulation(flat, triangles, rings, minX, minZ, maxX, maxZ, labelX, labelZ);
    }

    /** Strips non-finite points, consecutive duplicates, and closing duplicate vertex. */
    private static double[] cleanRing(final List<Point2D> ring) {
        if (ring == null || ring.size() < 3) {
            return null;
        }
        final double[] buf = new double[ring.size() * 2];
        int count = 0;
        for (final Point2D pt : ring) {
            if (pt == null || !Double.isFinite(pt.x()) || !Double.isFinite(pt.z())) {
                return null;
            }
            if (count > 0 && buf[count - 2] == pt.x() && buf[count - 1] == pt.z()) {
                continue;
            }
            buf[count++] = pt.x();
            buf[count++] = pt.z();
        }
        while (count >= 4 && buf[0] == buf[count - 2] && buf[1] == buf[count - 1]) {
            count -= 2;
        }
        if (count < 6) {
            return null;
        }
        if (count == buf.length) {
            return buf;
        }
        final double[] trimmed = new double[count];
        System.arraycopy(buf, 0, trimmed, 0, count);
        return trimmed;
    }

    private static int[] earcut(
        final double[] data,
        final int[] holeIndices,
        final double minX,
        final double minY,
        final double maxX,
        final double maxY
    ) {
        final boolean hasHoles = holeIndices.length > 0;
        final int outerLen = hasHoles ? holeIndices[0] * 2 : data.length;
        Node outerNode = linkedList(data, 0, outerLen, true);
        if (outerNode == null || outerNode.next == outerNode.prev) {
            return new int[0];
        }

        if (hasHoles) {
            outerNode = eliminateHoles(data, holeIndices, outerNode);
        }

        double invSize = 0.0;
        if (data.length > 160) {
            final double size = Math.max(maxX - minX, maxY - minY);
            invSize = size != 0.0 ? 32767.0 / size : 0.0;
        }

        final IntList triangles = new IntList(Math.max(12, data.length));
        earcutLinked(outerNode, triangles, minX, minY, invSize, 0);
        return triangles.toArray();
    }

    private static Node linkedList(
        final double[] data,
        final int start,
        final int end,
        final boolean clockwise
    ) {
        Node last = null;
        if (clockwise == (signedArea(data, start, end) > 0.0)) {
            for (int i = start; i < end; i += 2) {
                last = insertNode(i / 2, data[i], data[i + 1], last);
            }
        } else {
            for (int i = end - 2; i >= start; i -= 2) {
                last = insertNode(i / 2, data[i], data[i + 1], last);
            }
        }
        if (last != null && equals(last, last.next)) {
            removeNode(last);
            last = last.next;
        }
        return last;
    }

    private static Node filterPoints(final Node start, Node end) {
        if (start == null) {
            return null;
        }
        if (end == null) {
            end = start;
        }
        Node p = start;
        boolean again;
        do {
            again = false;
            if (!p.steiner && (equals(p, p.next) || area(p.prev, p, p.next) == 0.0)) {
                removeNode(p);
                p = end = p.prev;
                if (p == p.next) {
                    break;
                }
                again = true;
            } else {
                p = p.next;
            }
        } while (again || p != end);
        return end;
    }

    private static void earcutLinked(
        Node ear,
        final IntList triangles,
        final double minX,
        final double minY,
        final double invSize,
        final int pass
    ) {
        if (ear == null) {
            return;
        }
        if (pass == 0 && invSize != 0.0) {
            indexCurve(ear, minX, minY, invSize);
        }

        Node stop = ear;
        while (ear.prev != ear.next) {
            final Node prev = ear.prev;
            final Node next = ear.next;
            if (invSize != 0.0 ? isEarHashed(ear, minX, minY, invSize) : isEar(ear)) {
                triangles.add(prev.i, ear.i, next.i);
                removeNode(ear);
                ear = next.next;
                stop = next.next;
                continue;
            }
            ear = next;
            if (ear == stop) {
                if (pass == 0) {
                    earcutLinked(filterPoints(ear, null), triangles, minX, minY, invSize, 1);
                } else if (pass == 1) {
                    ear = cureLocalIntersections(filterPoints(ear, null), triangles);
                    earcutLinked(ear, triangles, minX, minY, invSize, 2);
                } else if (pass == 2) {
                    splitEarcut(ear, triangles, minX, minY, invSize);
                }
                break;
            }
        }
    }

    private static boolean isEar(final Node ear) {
        final Node a = ear.prev;
        final Node b = ear;
        final Node c = ear.next;
        if (area(a, b, c) >= 0.0) {
            return false;
        }
        final double ax = a.x, bx = b.x, cx = c.x;
        final double ay = a.y, by = b.y, cy = c.y;
        final double x0 = Math.min(ax, Math.min(bx, cx));
        final double y0 = Math.min(ay, Math.min(by, cy));
        final double x1 = Math.max(ax, Math.max(bx, cx));
        final double y1 = Math.max(ay, Math.max(by, cy));

        Node p = c.next;
        while (p != a) {
            if (p.x >= x0 && p.x <= x1 && p.y >= y0 && p.y <= y1
                && pointInTriangleExceptFirst(ax, ay, bx, by, cx, cy, p.x, p.y)
                && area(p.prev, p, p.next) >= 0.0) {
                return false;
            }
            p = p.next;
        }
        return true;
    }

    private static boolean isEarHashed(
        final Node ear,
        final double minX,
        final double minY,
        final double invSize
    ) {
        final Node a = ear.prev;
        final Node b = ear;
        final Node c = ear.next;
        if (area(a, b, c) >= 0.0) {
            return false;
        }
        final double ax = a.x, bx = b.x, cx = c.x;
        final double ay = a.y, by = b.y, cy = c.y;
        final double x0 = Math.min(ax, Math.min(bx, cx));
        final double y0 = Math.min(ay, Math.min(by, cy));
        final double x1 = Math.max(ax, Math.max(bx, cx));
        final double y1 = Math.max(ay, Math.max(by, cy));

        final int minZ = zOrder(x0, y0, minX, minY, invSize);
        final int maxZ = zOrder(x1, y1, minX, minY, invSize);

        Node p = ear.prevZ;
        Node n = ear.nextZ;

        while (p != null && p.z >= minZ && n != null && n.z <= maxZ) {
            if (p.x >= x0 && p.x <= x1 && p.y >= y0 && p.y <= y1 && p != a && p != c
                && pointInTriangleExceptFirst(ax, ay, bx, by, cx, cy, p.x, p.y)
                && area(p.prev, p, p.next) >= 0.0) {
                return false;
            }
            p = p.prevZ;

            if (n.x >= x0 && n.x <= x1 && n.y >= y0 && n.y <= y1 && n != a && n != c
                && pointInTriangleExceptFirst(ax, ay, bx, by, cx, cy, n.x, n.y)
                && area(n.prev, n, n.next) >= 0.0) {
                return false;
            }
            n = n.nextZ;
        }

        while (p != null && p.z >= minZ) {
            if (p.x >= x0 && p.x <= x1 && p.y >= y0 && p.y <= y1 && p != a && p != c
                && pointInTriangleExceptFirst(ax, ay, bx, by, cx, cy, p.x, p.y)
                && area(p.prev, p, p.next) >= 0.0) {
                return false;
            }
            p = p.prevZ;
        }

        while (n != null && n.z <= maxZ) {
            if (n.x >= x0 && n.x <= x1 && n.y >= y0 && n.y <= y1 && n != a && n != c
                && pointInTriangleExceptFirst(ax, ay, bx, by, cx, cy, n.x, n.y)
                && area(n.prev, n, n.next) >= 0.0) {
                return false;
            }
            n = n.nextZ;
        }
        return true;
    }

    private static Node cureLocalIntersections(Node start, final IntList triangles) {
        Node p = start;
        do {
            final Node a = p.prev;
            final Node b = p.next.next;
            if (!equals(a, b) && intersects(a, p, p.next, b) && locallyInside(a, b) && locallyInside(b, a)) {
                triangles.add(a.i, p.i, b.i);
                removeNode(p);
                removeNode(p.next);
                p = start = b;
            }
            p = p.next;
        } while (p != start);
        return filterPoints(p, null);
    }

    private static void splitEarcut(
        final Node start,
        final IntList triangles,
        final double minX,
        final double minY,
        final double invSize
    ) {
        Node a = start;
        do {
            Node b = a.next.next;
            while (b != a.prev) {
                if (a.i != b.i && isValidDiagonal(a, b)) {
                    Node c = splitPolygon(a, b);
                    a = filterPoints(a, a.next);
                    c = filterPoints(c, c.next);
                    earcutLinked(a, triangles, minX, minY, invSize, 0);
                    earcutLinked(c, triangles, minX, minY, invSize, 0);
                    return;
                }
                b = b.next;
            }
            a = a.next;
        } while (a != start);
    }

    private static Node eliminateHoles(
        final double[] data,
        final int[] holeIndices,
        Node outerNode
    ) {
        final List<Node> queue = new ArrayList<>(holeIndices.length);
        for (int i = 0; i < holeIndices.length; i++) {
            final int start = holeIndices[i] * 2;
            final int end = i < holeIndices.length - 1 ? holeIndices[i + 1] * 2 : data.length;
            final Node list = linkedList(data, start, end, false);
            if (list != null) {
                if (list == list.next) {
                    list.steiner = true;
                }
                queue.add(getLeftmost(list));
            }
        }
        queue.sort(Comparator.comparingDouble((Node n) -> n.x).thenComparingDouble(n -> n.y));
        for (final Node hole : queue) {
            outerNode = eliminateHole(hole, outerNode);
        }
        return outerNode;
    }

    private static Node eliminateHole(final Node hole, Node outerNode) {
        final Node bridge = findHoleBridge(hole, outerNode);
        if (bridge == null) {
            return outerNode;
        }
        final Node bridgeReverse = splitPolygon(bridge, hole);
        filterPoints(bridgeReverse, bridgeReverse.next);
        return filterPoints(bridge, bridge.next);
    }

    private static Node findHoleBridge(final Node hole, final Node outerNode) {
        Node p = outerNode;
        final double hx = hole.x;
        final double hy = hole.y;
        double qx = Double.NEGATIVE_INFINITY;
        Node m = null;

        if (equals(hole, p)) {
            return p;
        }
        do {
            if (equals(hole, p.next)) {
                return p.next;
            }
            if (hy <= p.y && hy >= p.next.y && p.next.y != p.y) {
                final double x = p.x + (hy - p.y) * (p.next.x - p.x) / (p.next.y - p.y);
                if (x <= hx && x > qx) {
                    qx = x;
                    m = p.x < p.next.x ? p : p.next;
                    if (x == hx) {
                        return m;
                    }
                }
            }
            p = p.next;
        } while (p != outerNode);

        if (m == null) {
            return null;
        }

        final Node stop = m;
        final double mx = m.x;
        final double my = m.y;
        double tanMin = Double.POSITIVE_INFINITY;
        p = m;

        do {
            if (hx >= p.x && p.x >= mx && hx != p.x
                && pointInTriangle(hy < my ? hx : qx, hy, mx, my, hy < my ? qx : hx, hy, p.x, p.y)) {
                final double tan = Math.abs(hy - p.y) / (hx - p.x);
                if (locallyInside(p, hole)
                    && (tan < tanMin || (tan == tanMin && (p.x > m.x || (p.x == m.x && sectorContainsSector(m, p)))))) {
                    m = p;
                    tanMin = tan;
                }
            }
            p = p.next;
        } while (p != stop);

        return m;
    }

    private static boolean sectorContainsSector(final Node m, final Node p) {
        return area(m.prev, m, p.prev) < 0.0 && area(p.next, m, m.next) < 0.0;
    }

    private static void indexCurve(
        final Node start,
        final double minX,
        final double minY,
        final double invSize
    ) {
        Node p = start;
        do {
            if (p.z == 0) {
                p.z = zOrder(p.x, p.y, minX, minY, invSize);
            }
            p.prevZ = p.prev;
            p.nextZ = p.next;
            p = p.next;
        } while (p != start);

        p.prevZ.nextZ = null;
        p.prevZ = null;
        sortLinked(p);
    }

    private static Node sortLinked(Node list) {
        int inSize = 1;
        int numMerges;
        do {
            Node p = list;
            list = null;
            Node tail = null;
            numMerges = 0;

            while (p != null) {
                numMerges++;
                Node q = p;
                int pSize = 0;
                for (int i = 0; i < inSize; i++) {
                    pSize++;
                    q = q.nextZ;
                    if (q == null) {
                        break;
                    }
                }
                int qSize = inSize;

                while (pSize > 0 || (qSize > 0 && q != null)) {
                    final Node e;
                    if (pSize != 0 && (qSize == 0 || q == null || p.z <= q.z)) {
                        e = p;
                        p = p.nextZ;
                        pSize--;
                    } else {
                        e = q;
                        q = q.nextZ;
                        qSize--;
                    }
                    if (tail != null) {
                        tail.nextZ = e;
                    } else {
                        list = e;
                    }
                    e.prevZ = tail;
                    tail = e;
                }
                p = q;
            }
            if (tail != null) {
                tail.nextZ = null;
            }
            inSize *= 2;
        } while (numMerges > 1);
        return list;
    }

    private static int zOrder(
        final double x,
        final double y,
        final double minX,
        final double minY,
        final double invSize
    ) {
        int ix = (int) ((x - minX) * invSize);
        int iy = (int) ((y - minY) * invSize);
        ix = Math.max(0, Math.min(32767, ix));
        iy = Math.max(0, Math.min(32767, iy));

        ix = (ix | (ix << 8)) & 0x00FF00FF;
        ix = (ix | (ix << 4)) & 0x0F0F0F0F;
        ix = (ix | (ix << 2)) & 0x33333333;
        ix = (ix | (ix << 1)) & 0x55555555;

        iy = (iy | (iy << 8)) & 0x00FF00FF;
        iy = (iy | (iy << 4)) & 0x0F0F0F0F;
        iy = (iy | (iy << 2)) & 0x33333333;
        iy = (iy | (iy << 1)) & 0x55555555;

        return ix | (iy << 1);
    }

    private static Node getLeftmost(final Node start) {
        Node p = start;
        Node leftmost = start;
        do {
            if (p.x < leftmost.x || (p.x == leftmost.x && p.y < leftmost.y)) {
                leftmost = p;
            }
            p = p.next;
        } while (p != start);
        return leftmost;
    }

    private static boolean pointInTriangle(
        final double ax, final double ay,
        final double bx, final double by,
        final double cx, final double cy,
        final double px, final double py
    ) {
        return (cx - px) * (ay - py) >= (ax - px) * (cy - py)
            && (ax - px) * (by - py) >= (bx - px) * (ay - py)
            && (bx - px) * (cy - py) >= (cx - px) * (by - py);
    }

    private static boolean pointInTriangleExceptFirst(
        final double ax, final double ay,
        final double bx, final double by,
        final double cx, final double cy,
        final double px, final double py
    ) {
        return !(ax == px && ay == py) && pointInTriangle(ax, ay, bx, by, cx, cy, px, py);
    }

    private static boolean isValidDiagonal(final Node a, final Node b) {
        return a.next.i != b.i && a.prev.i != b.i && !intersectsPolygon(a, b)
            && ((locallyInside(a, b) && locallyInside(b, a) && middleInside(a, b)
                && (area(a.prev, a, b.prev) != 0.0 || area(a, b.prev, b) != 0.0))
                || (equals(a, b) && area(a.prev, a, a.next) > 0.0 && area(b.prev, b, b.next) > 0.0));
    }

    private static double area(final Node p, final Node q, final Node r) {
        return (q.y - p.y) * (r.x - q.x) - (q.x - p.x) * (r.y - q.y);
    }

    private static boolean equals(final Node p1, final Node p2) {
        return p1.x == p2.x && p1.y == p2.y;
    }

    private static boolean intersects(final Node p1, final Node q1, final Node p2, final Node q2) {
        final int o1 = sign(area(p1, q1, p2));
        final int o2 = sign(area(p1, q1, q2));
        final int o3 = sign(area(p2, q2, p1));
        final int o4 = sign(area(p2, q2, q1));
        if (o1 != o2 && o3 != o4) {
            return true;
        }
        if (o1 == 0 && onSegment(p1, p2, q1)) return true;
        if (o2 == 0 && onSegment(p1, q2, q1)) return true;
        if (o3 == 0 && onSegment(p2, p1, q2)) return true;
        return o4 == 0 && onSegment(p2, q1, q2);
    }

    private static boolean onSegment(final Node p, final Node q, final Node r) {
        return q.x <= Math.max(p.x, r.x) && q.x >= Math.min(p.x, r.x)
            && q.y <= Math.max(p.y, r.y) && q.y >= Math.min(p.y, r.y);
    }

    private static int sign(final double num) {
        return num > 0.0 ? 1 : (num < 0.0 ? -1 : 0);
    }

    private static boolean intersectsPolygon(final Node a, final Node b) {
        Node p = a;
        do {
            if (p.i != a.i && p.next.i != a.i && p.i != b.i && p.next.i != b.i
                && intersects(p, p.next, a, b)) {
                return true;
            }
            p = p.next;
        } while (p != a);
        return false;
    }

    private static boolean locallyInside(final Node a, final Node b) {
        return area(a.prev, a, a.next) < 0.0
            ? area(a, b, a.next) >= 0.0 && area(a, a.prev, b) >= 0.0
            : area(a, b, a.prev) < 0.0 || area(a, a.next, b) < 0.0;
    }

    private static boolean middleInside(final Node a, final Node b) {
        Node p = a;
        boolean inside = false;
        final double px = (a.x + b.x) * 0.5;
        final double py = (a.y + b.y) * 0.5;
        do {
            if (((p.y > py) != (p.next.y > py)) && p.next.y != p.y
                && (px < (p.next.x - p.x) * (py - p.y) / (p.next.y - p.y) + p.x)) {
                inside = !inside;
            }
            p = p.next;
        } while (p != a);
        return inside;
    }

    private static Node splitPolygon(final Node a, final Node b) {
        final Node a2 = new Node(a.i, a.x, a.y);
        final Node b2 = new Node(b.i, b.x, b.y);
        final Node an = a.next;
        final Node bp = b.prev;

        a.next = b;
        b.prev = a;

        a2.next = an;
        an.prev = a2;

        b2.next = a2;
        a2.prev = b2;

        bp.next = b2;
        b2.prev = bp;

        return b2;
    }

    private static Node insertNode(final int i, final double x, final double y, final Node last) {
        final Node p = new Node(i, x, y);
        if (last == null) {
            p.prev = p;
            p.next = p;
        } else {
            p.next = last.next;
            p.prev = last;
            last.next.prev = p;
            last.next = p;
        }
        return p;
    }

    private static void removeNode(final Node p) {
        p.next.prev = p.prev;
        p.prev.next = p.next;
        if (p.prevZ != null) {
            p.prevZ.nextZ = p.nextZ;
        }
        if (p.nextZ != null) {
            p.nextZ.prevZ = p.prevZ;
        }
    }

    private static double signedArea(final double[] data, final int start, final int end) {
        double sum = 0.0;
        for (int i = start, j = end - 2; i < end; i += 2) {
            sum += (data[j] - data[i]) * (data[i + 1] + data[j + 1]);
            j = i;
        }
        return sum;
    }

    private static final class IntList {
        private int[] values;
        private int size;

        IntList(final int initialCapacity) {
            this.values = new int[Math.max(16, initialCapacity)];
        }

        void add(final int a, final int b, final int c) {
            if (size + 3 > values.length) {
                final int[] grown = new int[values.length * 2];
                System.arraycopy(values, 0, grown, 0, size);
                values = grown;
            }
            values[size++] = a;
            values[size++] = b;
            values[size++] = c;
        }

        int[] toArray() {
            final int[] out = new int[size];
            System.arraycopy(values, 0, out, 0, size);
            return out;
        }
    }
}
