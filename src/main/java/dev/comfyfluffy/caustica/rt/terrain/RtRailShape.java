package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import java.util.function.IntBinaryOperator;

/**
 * Rails with some thickness, cut out of their texture. Vanilla's are a picture that lies a sixteenth of a block above the
 * ground, and seen from low down in ray-traced light that is what they look like.
 *
 * <p>What the picture shows becomes boxes that stand on the ground: sleepers, plates and redstone up to where the picture
 * was, the two rails a sixteenth higher. They have the colours of the texels they are made of.
 */
final class RtRailShape {
    /** Takes one part: the quad that is being raised has its corners and its normal now. */
    interface Parts {
        void next();
    }

    /** Heights above the picture, in blocks: the ground, sleepers, rails. */
    private static final float[] HEIGHT = {-1.0f / 16.0f, 0.0f, 1.0f / 16.0f};
    /** How far the picture is to be lowered to lie on the ground, not quite in the plane of what is there. */
    static final float BELOW_PICTURE = 1.0f / 16.0f - 1.0e-3f;
    static final byte NOTHING = 0, SLEEPER = 1, RAIL = 2;
    /** Alpha from which the shaders take a texel for solid. */
    private static final int SOLID = 128;
    /** A rail with more faces than this stays flat: a detailed picture has no end of little steps. */
    private static final int MOST_FACES = 320;
    /** A rail is no wider than this share of the picture. */
    private static final int WIDEST_RAIL = 5;
    /** How far a face stays away from the border of its texels, in texels, not to show the ones beyond. */
    private static final float INSET = 0.02f;
    private static final float SAME_PLACE = 1.0e-3f;
    /** Floats per corner: place in the picture, height, texel. */
    private static final int CORNER = 5;

    /** The faces, four corners each: s and t from 0 to 1 across the picture, height in blocks, u and v from 0 to 1. */
    private final float[] corners;

    private RtRailShape(float[] corners) {
        this.corners = corners;
    }

    int faces() {
        return corners.length / (4 * CORNER);
    }

    /** Null for a picture that rails cannot be cut out of. */
    static RtRailShape of(IntBinaryOperator argb, int width, int height) {
        if (width < 8 || height < 8) {
            return null;
        }
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                pixels[y * width + x] = argb.applyAsInt(x, y);
            }
        }
        byte[] kinds = kinds(pixels, width, height);
        FloatArrayList out = new FloatArrayList();
        tops(kinds, width, height, out);
        sides(kinds, width, height, out);
        int faces = out.size() / (4 * CORNER);
        return faces == 0 || faces > MOST_FACES ? null : new RtRailShape(out.toFloatArray());
    }

    /** What each texel is a part of. */
    static byte[] kinds(int[] pixels, int width, int height) {
        byte[] kinds = new byte[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            kinds[i] = pixels[i] >>> 24 >= SOLID ? SLEEPER : NOTHING;
        }
        int left = 0, right = width - 1;
        while (left < width && !wholeColumn(kinds, width, height, left)) left++;
        while (right > left && !wholeColumn(kinds, width, height, right)) right--;
        if (left < right) {
            rail(pixels, kinds, width, height, left, 1);
            rail(pixels, kinds, width, height, right, -1);
        } else {
            bend(pixels, kinds, width, height);
        }
        return kinds;
    }

    private static boolean wholeColumn(byte[] kinds, int width, int height, int x) {
        for (int y = 0; y < height; y++) {
            if (kinds[y * width + x] == NOTHING) {
                return false;
            }
        }
        return true;
    }

    /** The outermost texels that go on from one end of the picture to the other, as far as they have one colour. */
    private static void rail(int[] pixels, byte[] kinds, int width, int height, int outer, int inward) {
        float[] first = columnColour(pixels, width, height, outer);
        for (int x = outer; Math.abs(x - outer) < Math.max(1, width / WIDEST_RAIL) && x >= 0 && x < width
                && wholeColumn(kinds, width, height, x)
                && distance(columnColour(pixels, width, height, x), first) < 0.02f; x += inward) {
            for (int y = 0; y < height; y++) {
                kinds[y * width + x] = RAIL;
            }
        }
    }

    /**
     * In a bend the rails run from the lower to the right border, around the corner between the two. Where they leave the
     * picture there is nothing but rail, and halfway between them nothing but sleepers: a texel is of the kind whose
     * colour it is closer to.
     */
    private static void bend(int[] pixels, byte[] kinds, int width, int height) {
        float[] metal = new float[4], wood = new float[4];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (kinds[y * width + x] == NOTHING) {
                    continue;
                }
                float s = (x + 0.5f) / width, t = (y + 0.5f) / height;
                float r = (float) Math.hypot(1.0f - s, 1.0f - t) * 16.0f;
                boolean leaves = Math.max(s, t) > 15.0f / 16.0f;
                float along = Math.min(s, t) * 16.0f;
                if (leaves && (along > 2.0f && along < 4.0f || along > 12.0f && along < 14.0f)) {
                    add(metal, pixels[y * width + x]);
                } else if (r > 5.5f && r < 10.5f) {
                    add(wood, pixels[y * width + x]);
                }
            }
        }
        if (metal[3] == 0.0f || wood[3] == 0.0f) {
            return;
        }
        float[] m = mean(metal), w = mean(wood);
        if (distance(m, w) < 0.01f) {
            return;
        }
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float r = (float) Math.hypot(1.0f - (x + 0.5f) / width, 1.0f - (y + 0.5f) / height) * 16.0f;
                float[] own = colour(pixels[y * width + x]);
                if (kinds[y * width + x] == SLEEPER && (r > 1.0f && r < 5.0f || r > 10.5f && r < 15.5f)
                        && distance(own, m) < distance(own, w)) {
                    kinds[y * width + x] = RAIL;
                }
            }
        }
    }

    private static float[] columnColour(int[] pixels, int width, int height, int x) {
        float[] sum = new float[4];
        for (int y = 0; y < height; y++) {
            add(sum, pixels[y * width + x]);
        }
        return mean(sum);
    }

    private static void add(float[] sum, int pixel) {
        sum[0] += pixel >> 16 & 0xFF;
        sum[1] += pixel >> 8 & 0xFF;
        sum[2] += pixel & 0xFF;
        sum[3]++;
    }

    private static float[] mean(float[] sum) {
        return tone(sum[0] / sum[3], sum[1] / sum[3], sum[2] / sum[3]);
    }

    private static float[] colour(int pixel) {
        return tone(pixel >> 16 & 0xFF, pixel >> 8 & 0xFF, pixel & 0xFF);
    }

    /** Hue and saturation count for more than brightness: a rail has its light and shade painted on. */
    private static float[] tone(float r, float g, float b) {
        float most = Math.max(1.0f, Math.max(r, Math.max(g, b)));
        return new float[] {r / most, g / most, b / most, most / 255.0f * 0.25f};
    }

    private static float distance(float[] a, float[] b) {
        float sum = 0.0f;
        for (int i = 0; i < a.length; i++) {
            sum += (a[i] - b[i]) * (a[i] - b[i]);
        }
        return sum;
    }

    /** The upper sides, as few rectangles as a simple search finds. */
    private static void tops(byte[] kinds, int width, int height, FloatArrayList out) {
        boolean[] done = new boolean[kinds.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                byte kind = kinds[y * width + x];
                if (kind == NOTHING || done[y * width + x]) {
                    continue;
                }
                int x1 = x + 1, y1 = y + 1;
                while (y1 < height && row(kinds, done, width, kind, y1, x, x1)) y1++;
                boolean wider = true;
                while (x1 < width && wider) {
                    for (int k = y; k < y1 && wider; k++) {
                        wider = kinds[k * width + x1] == kind && !done[k * width + x1];
                    }
                    x1 += wider ? 1 : 0;
                }
                for (int k = y; k < y1; k++) {
                    java.util.Arrays.fill(done, k * width + x, k * width + x1, true);
                }
                float h = HEIGHT[kind];
                corner(out, x, y, h, x + INSET, y + INSET, width, height);
                corner(out, x, y1, h, x + INSET, y1 - INSET, width, height);
                corner(out, x1, y1, h, x1 - INSET, y1 - INSET, width, height);
                corner(out, x1, y, h, x1 - INSET, y + INSET, width, height);
            }
        }
    }

    private static boolean row(byte[] kinds, boolean[] done, int width, byte kind, int y, int x0, int x1) {
        for (int x = x0; x < x1; x++) {
            if (kinds[y * width + x] != kind || done[y * width + x]) {
                return false;
            }
        }
        return true;
    }

    /** The sides, from each border between a higher and a lower texel down to the ground. */
    private static void sides(byte[] kinds, int width, int height, FloatArrayList out) {
        for (int line = 0; line <= width; line++) {
            for (int toward = -1; toward <= 1; toward += 2) {
                int own = toward < 0 ? line : line - 1;
                for (int from = 0, to; from < height; from = to) {
                    to = from + 1;
                    byte kind = sideKind(kinds, width, height, own, from, toward, 0);
                    if (kind == NOTHING) {
                        continue;
                    }
                    while (to < height && sideKind(kinds, width, height, own, to, toward, 0) == kind) to++;
                    side(kinds, width, height, out, kind, line, own, toward, from, to, false);
                }
            }
        }
        for (int line = 0; line <= height; line++) {
            for (int toward = -1; toward <= 1; toward += 2) {
                int own = toward < 0 ? line : line - 1;
                for (int from = 0, to; from < width; from = to) {
                    to = from + 1;
                    byte kind = sideKind(kinds, width, height, from, own, 0, toward);
                    if (kind == NOTHING) {
                        continue;
                    }
                    while (to < width && sideKind(kinds, width, height, to, own, 0, toward) == kind) to++;
                    side(kinds, width, height, out, kind, line, own, toward, from, to, true);
                }
            }
        }
    }

    private static byte kindAt(byte[] kinds, int width, int height, int x, int y) {
        return x < 0 || y < 0 || x >= width || y >= height ? NOTHING : kinds[y * width + x];
    }

    /** The kind of the texel if it stands higher than the next one that way. */
    private static byte sideKind(byte[] kinds, int width, int height, int x, int y, int dx, int dy) {
        byte own = kindAt(kinds, width, height, x, y);
        return own > kindAt(kinds, width, height, x + dx, y + dy) ? own : NOTHING;
    }

    /** One side: its picture is that of the texels behind it, folded down. */
    private static void side(byte[] kinds, int width, int height, FloatArrayList out, byte kind, int line, int own,
                             int toward, int from, int to, boolean level) {
        int size = level ? height : width;
        int depth = 1;
        int wanted = Math.max(1, Math.round((HEIGHT[kind] - HEIGHT[NOTHING]) * size));
        while (depth < wanted && allOf(kinds, width, height, kind, own - toward * depth, from, to, level)) depth++;
        float top = toward < 0 ? line + INSET : line - INSET;
        float bottom = toward < 0 ? line + depth - INSET : line - depth + INSET;
        float a = from + INSET, b = to - INSET;
        if (level) {
            corner(out, from, line, HEIGHT[kind], a, top, width, height);
            corner(out, from, line, HEIGHT[NOTHING], a, bottom, width, height);
            corner(out, to, line, HEIGHT[NOTHING], b, bottom, width, height);
            corner(out, to, line, HEIGHT[kind], b, top, width, height);
        } else {
            corner(out, line, from, HEIGHT[kind], top, a, width, height);
            corner(out, line, from, HEIGHT[NOTHING], bottom, a, width, height);
            corner(out, line, to, HEIGHT[NOTHING], bottom, b, width, height);
            corner(out, line, to, HEIGHT[kind], top, b, width, height);
        }
    }

    private static boolean allOf(byte[] kinds, int width, int height, byte kind, int across, int from, int to,
                                 boolean level) {
        for (int along = from; along < to; along++) {
            if (kindAt(kinds, width, height, level ? along : across, level ? across : along) != kind) {
                return false;
            }
        }
        return true;
    }

    private static void corner(FloatArrayList out, float x, float y, float h, float u, float v, int width, int height) {
        out.add(x / width);
        out.add(y / height);
        out.add(h);
        out.add(u / width);
        out.add(v / height);
    }

    /**
     * Turn {@code q} into each of the parts in turn, and leave it as it was. False, with nothing done, for a quad that is
     * not the whole picture lying on the ground or on a slope.
     *
     * @param u0 where the sprite lies in the atlas: from {@code u0, v0} to {@code u1, v1}
     */
    boolean raise(RtCoplanarQuads.Quad q, float u0, float v0, float u1, float v1, Parts out) {
        int origin = -1, alongS = -1, alongT = -1;
        for (int k = 0; k < 4; k++) {
            float s = (RtPictureAxes.u(q.uv[k]) - u0) / (u1 - u0), t = (RtPictureAxes.v(q.uv[k]) - v0) / (v1 - v0);
            boolean left = Math.abs(s) < SAME_PLACE, upper = Math.abs(t) < SAME_PLACE;
            if (!left && Math.abs(s - 1.0f) >= SAME_PLACE || !upper && Math.abs(t - 1.0f) >= SAME_PLACE) {
                return false;
            }
            if (left && upper) origin = k;
            else if (upper) alongS = k;
            else if (left) alongT = k;
        }
        if (origin < 0 || alongS < 0 || alongT < 0 || Math.abs(q.ny) < 0.5f) {
            return false;
        }
        float ox = q.x[origin], oy = q.y[origin], oz = q.z[origin];
        float sx = q.x[alongS] - ox, sy = q.y[alongS] - oy, sz = q.z[alongS] - oz;
        float tx = q.x[alongT] - ox, ty = q.y[alongT] - oy, tz = q.z[alongT] - oz;
        float[] x = q.x.clone(), y = q.y.clone(), z = q.z.clone();
        long[] uv = q.uv.clone();
        float nx = q.nx, ny = q.ny, nz = q.nz;
        for (int i = 0; i < corners.length; ) {
            for (int k = 0; k < 4; k++, i += CORNER) {
                float s = corners[i], t = corners[i + 1];
                q.x[k] = ox + s * sx + t * tx;
                q.y[k] = oy + s * sy + t * ty + corners[i + 2];
                q.z[k] = oz + s * sz + t * tz;
                q.uv[k] = RtPictureAxes.uv(u0 + corners[i + 3] * (u1 - u0), v0 + corners[i + 4] * (v1 - v0));
            }
            float ax = q.x[1] - q.x[0], ay = q.y[1] - q.y[0], az = q.z[1] - q.z[0];
            float bx = q.x[3] - q.x[0], by = q.y[3] - q.y[0], bz = q.z[3] - q.z[0];
            float cx = ay * bz - az * by, cy = az * bx - ax * bz, cz = ax * by - ay * bx;
            float length = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            q.nx = cx / length;
            q.ny = cy / length;
            q.nz = cz / length;
            out.next();
        }
        System.arraycopy(x, 0, q.x, 0, 4);
        System.arraycopy(y, 0, q.y, 0, 4);
        System.arraycopy(z, 0, q.z, 0, 4);
        System.arraycopy(uv, 0, q.uv, 0, 4);
        q.nx = nx;
        q.ny = ny;
        q.nz = nz;
        return true;
    }
}
