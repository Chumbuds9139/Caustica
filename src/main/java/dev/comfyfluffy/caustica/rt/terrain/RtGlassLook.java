package dev.comfyfluffy.caustica.rt.terrain;

import java.util.function.IntBinaryOperator;

/**
 * What the texture of a glass block is made of: a middle of one colour and a frame around it. Whatever else is in the
 * middle (vanilla draws glints there) is not worth keeping: on glass that shows real reflections it is dirt.
 *
 * <p>All places are shares of the picture's width or height.
 */
final class RtGlassLook {
    /** Colours that differ by no more than this in every channel are one colour. */
    private static final int SAME = 8;
    /** A frame wider than this share of the picture is not a frame. */
    private static final int MAX_FRAME = 4;
    /** Marks a light filter as given (TerrainPrim.tint.w), whatever the colour. */
    private static final int GIVEN = 1 << 28;

    final int width, height;
    /** Width of the frame at each border. */
    final float left, top, right, bottom;
    /**
     * Where along each border the frame looks as it does in most places: v at the left and right one, u at the upper
     * and lower one. Painted corners and specks would come again with every block of a long frame.
     */
    final float plainLeft, plainTop, plainRight, plainBottom;
    /** The middle of a texel that has the colour of the middle. */
    final float clearU, clearV;
    /** The mean colour of the middle and of the frame, for light that passes: {@link #filter}. */
    final float middleFilter, frameFilter;
    private final boolean[] clear;

    private RtGlassLook(int width, int height, int[] frame, int[] plain, int clearX, int clearY, float middleFilter,
                        float frameFilter, boolean[] clear) {
        this.width = width;
        this.height = height;
        left = frame[0] / (float) width;
        top = frame[1] / (float) height;
        right = frame[2] / (float) width;
        bottom = frame[3] / (float) height;
        plainLeft = (plain[0] + 0.5f) / height;
        plainTop = (plain[1] + 0.5f) / width;
        plainRight = (plain[2] + 0.5f) / height;
        plainBottom = (plain[3] + 0.5f) / width;
        clearU = (clearX + 0.5f) / width;
        clearV = (clearY + 0.5f) / height;
        this.middleFilter = middleFilter;
        this.frameFilter = frameFilter;
        this.clear = clear;
    }

    /** Null for a picture whose middle is not of one colour: it stays as it is. */
    static RtGlassLook of(IntBinaryOperator argb, int width, int height) {
        if (width < 8 || height < 8) {
            return null;
        }
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                pixels[y * width + x] = argb.applyAsInt(x, y);
            }
        }
        int middle = mostCommon(pixels, width, height);
        boolean[] clear = new boolean[pixels.length];
        int count = 0, clearX = -1, clearY = -1, nearest = Integer.MAX_VALUE;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = pixels[y * width + x];
                clear[y * width + x] = same(pixel, middle);
                int dx = 2 * x + 1 - width, dy = 2 * y + 1 - height;
                if (seen(pixel) == seen(middle) && dx * dx + dy * dy < nearest) {
                    nearest = dx * dx + dy * dy;
                    clearX = x;
                    clearY = y;
                }
                if (clear[y * width + x] && inMiddle(x, width) && inMiddle(y, height)) {
                    count++;
                }
            }
        }
        if (count * 4 < 3 * (width - 2 * (width / 8)) * (height - 2 * (height / 8))) {
            return null;
        }
        int[] frame = new int[4];
        for (int side = 0; side < 4; side++) {
            int size = (side & 1) == 0 ? width : height;
            while (frame[side] <= size / MAX_FRAME && !clearLine(clear, width, height, side, frame[side])) {
                frame[side]++;
            }
            if (frame[side] > size / MAX_FRAME) {
                return null;
            }
        }
        int[] plain = new int[4];
        for (int side = 0; side < 4; side++) {
            plain[side] = plainPlace(pixels, width, height, frame, side);
        }
        return new RtGlassLook(width, height, frame, plain, clearX, clearY,
                filter(pixels, i -> clear[i]),
                filter(pixels, i -> i % width < frame[0] || i % width >= width - frame[2]
                        || i / width < frame[1] || i / width >= height - frame[3]), clear);
    }

    /** Whether most of what the quad shows of the picture between these borders is the middle. */
    boolean mostlyClear(float u0, float v0, float u1, float v1) {
        int x0 = Math.round(Math.max(u0, left) * width), x1 = Math.round(Math.min(u1, 1.0f - right) * width);
        int y0 = Math.round(Math.max(v0, top) * height), y1 = Math.round(Math.min(v1, 1.0f - bottom) * height);
        int count = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                if (clear[y * width + x]) {
                    count++;
                }
            }
        }
        return count * 2 > (x1 - x0) * (y1 - y0);
    }

    /** Transparent pixels are alike, whatever colour a paint program left in them. */
    private static int seen(int argb) {
        return argb >>> 24 == 0 ? 0 : argb;
    }

    private static boolean same(int a, int b) {
        if (a >>> 24 == 0 || b >>> 24 == 0) {
            return Math.abs((a >>> 24) - (b >>> 24)) <= SAME;
        }
        for (int shift = 0; shift < 32; shift += 8) {
            if (Math.abs((a >>> shift & 255) - (b >>> shift & 255)) > SAME) {
                return false;
            }
        }
        return true;
    }

    private static boolean inMiddle(int at, int size) {
        return at >= size / 8 && at < size - size / 8;
    }

    private static int mostCommon(int[] pixels, int width, int height) {
        int[] sorted = new int[pixels.length];
        int n = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (inMiddle(i % width, width) && inMiddle(i / width, height)) {
                sorted[n++] = seen(pixels[i]);
            }
        }
        return mostCommon(sorted, n);
    }

    /** The value that the first {@code n} hold most often. They are in order afterwards. */
    private static int mostCommon(int[] sorted, int n) {
        java.util.Arrays.sort(sorted, 0, n);
        int best = sorted[0], bestRun = 0;
        for (int i = 0, run = 0; i < n; i++) {
            run = i > 0 && sorted[i] == sorted[i - 1] ? run + 1 : 1;
            if (run > bestRun) {
                bestRun = run;
                best = sorted[i];
            }
        }
        return best;
    }

    /** Whether most of this line, counted from a border (left, top, right, bottom), is middle. The corners do not count. */
    private static boolean clearLine(boolean[] clear, int width, int height, int side, int line) {
        int length = (side & 1) == 0 ? height : width;
        int count = 0, all = 0;
        for (int i = length / 4; i < length - length / 4; i++, all++) {
            int x = side == 0 ? line : side == 2 ? width - 1 - line : i;
            int y = side == 1 ? line : side == 3 ? height - 1 - line : i;
            if (clear[y * width + x]) {
                count++;
            }
        }
        return count * 2 > all;
    }

    /** The place along a border, its corners left out, whose texels across the frame are the most common ones. */
    private static int plainPlace(int[] pixels, int width, int height, int[] frame, int side) {
        boolean upright = (side & 1) == 0;
        int from = frame[upright ? 1 : 0], to = (upright ? height : width) - frame[upright ? 3 : 2];
        int[] looks = new int[to - from];
        for (int i = from; i < to; i++) {
            for (int line = 0; line < frame[side]; line++) {
                int x = side == 0 ? line : side == 2 ? width - 1 - line : i;
                int y = side == 1 ? line : side == 3 ? height - 1 - line : i;
                looks[i - from] = looks[i - from] * 31 + seen(pixels[y * width + x]);
            }
        }
        int common = mostCommon(looks.clone(), looks.length);
        int middle = looks.length / 2, best = 0;
        for (int i = 0; i < looks.length; i++) {
            if (looks[i] == common && (looks[best] != common || Math.abs(i - middle) < Math.abs(best - middle))) {
                best = i;
            }
        }
        return from + best;
    }

    /**
     * The mean colour of some pixels as TerrainPrim.tint.w holds it: seven bits each of red, green, blue and alpha, and
     * a mark. These bits never make a float that is not a number.
     */
    private static float filter(int[] pixels, java.util.function.IntPredicate counts) {
        long a = 0, r = 0, g = 0, b = 0;
        int n = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (counts.test(i)) {
                a += pixels[i] >>> 24;
                r += pixels[i] >>> 16 & 255;
                g += pixels[i] >>> 8 & 255;
                b += pixels[i] & 255;
                n++;
            }
        }
        return n == 0 ? 0.0f : Float.intBitsToFloat(GIVEN | seven(a, n) << 21 | seven(b, n) << 14 | seven(g, n) << 7
                | seven(r, n));
    }

    private static int seven(long sum, int n) {
        return Math.round(sum * 127.0f / (255.0f * n));
    }
}
