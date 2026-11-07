package org.dynmap.hdmap;

import static org.dynmap.JSONUtils.s;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.dynmap.Color;
import org.dynmap.ConfigurationNode;
import org.dynmap.DynmapCore;
import org.dynmap.common.DynmapCommandSender;
import org.dynmap.common.chunk.GenericMapChunkCache;
import org.dynmap.exporter.OBJExport;
import org.dynmap.renderer.DynmapBlockState;
import org.dynmap.utils.BlockStep;
import org.dynmap.utils.DynLongHashMap;
import org.dynmap.utils.MapChunkCache;
import org.dynmap.utils.MapIterator;
import org.json.simple.JSONObject;

/**
 * Heatmap shader driven by a numeric value stored in each chunk's persistent data
 * (ChunkBukkitValues), such as a Denizen chunk flag.
 * <p>
 * Terrain is rendered with the configured texture pack (like TexturePackHDShader), optionally
 * desaturated, and then tinted per chunk with a color gradient based on the value.
 * <p>
 * Configuration (in addition to the TexturePackHDShader settings such as texturepack/biomeshaded):
 * <ul>
 * <li>pdc-key: namespaced persistent data key (e.g. "denizen:flag_chunk_pool")</li>
 * <li>path: optional dot separated path inside a Denizen map value (e.g. "green")</li>
 * <li>min / max: value range mapped to the gradient (values are clamped)</li>
 * <li>scale: "log" (default), "sqrt" or "linear"</li>
 * <li>hide-at-min: if true (default), values at or below min get no tint</li>
 * <li>color-low / color-high: gradient colors (hex RRGGBB)</li>
 * <li>opacity-min / opacity-max: tint opacity at min and max value (0.0-1.0)</li>
 * <li>desaturate: how much to desaturate the terrain (0.0-1.0)</li>
 * </ul>
 * The value is read when the chunk is rendered; tiles are not re-rendered just because the value changes.
 */
public class ChunkFlagHDShader implements HDShader {
    private final String name;
    private final TexturePackHDShader base;
    private final String pdcKey;
    private final String[] path;
    private final double min;
    private final double max;
    private final String scale;
    private final boolean hideAtMin;
    private final int[] lowRGB;
    private final int[] highRGB;
    private final double opacityMin;
    private final double opacityMax;
    private final double desaturate;

    public ChunkFlagHDShader(DynmapCore core, ConfigurationNode configuration) {
        name = configuration.getString("name", "chunkflag");
        base = new TexturePackHDShader(core, configuration);
        pdcKey = configuration.getString("pdc-key", "denizen:flag_chunk_flux");
        String p = configuration.getString("path", "");
        path = ((p == null) || p.isEmpty()) ? new String[0] : p.split("\\.");
        min = configuration.getDouble("min", 0.0);
        double mx = configuration.getDouble("max", 1000.0);
        max = (mx > min) ? mx : (min + 1.0);
        scale = configuration.getString("scale", "log").toLowerCase();
        hideAtMin = configuration.getBoolean("hide-at-min", true);
        lowRGB = parseRGB(configuration.getString("color-low", "FFFF80"), 0xFFFF80);
        highRGB = parseRGB(configuration.getString("color-high", "FF0000"), 0xFF0000);
        opacityMin = clamp01(configuration.getDouble("opacity-min", 0.1));
        opacityMax = clamp01(configuration.getDouble("opacity-max", 0.8));
        desaturate = clamp01(configuration.getDouble("desaturate", 0.6));
        GenericMapChunkCache.addTrackedPDCKey(pdcKey);
    }

    private static double clamp01(double v) {
        return (v < 0.0) ? 0.0 : ((v > 1.0) ? 1.0 : v);
    }

    private static int[] parseRGB(String s, int def) {
        int v = def;
        if (s != null) {
            String t = s.trim();
            if (t.startsWith("#")) t = t.substring(1);
            if (t.startsWith("0x") || t.startsWith("0X")) t = t.substring(2);
            try {
                v = Integer.parseInt(t, 16);
            } catch (NumberFormatException nfx) {
                v = def;
            }
        }
        return new int[] { (v >> 16) & 0xFF, (v >> 8) & 0xFF, v & 0xFF };
    }

    /* ------------------------------------------------------------------ */
    /* Denizen value parsing: map@[key=value;key2=map@[...]] with __value  */
    /* ------------------------------------------------------------------ */

    static Object parseDenizen(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.startsWith("map@[") && t.endsWith("]")) {
            Map<String, Object> m = new HashMap<String, Object>();
            String body = t.substring(5, t.length() - 1);
            int depth = 0;
            int start = 0;
            for (int i = 0; i <= body.length(); i++) {
                char c = (i < body.length()) ? body.charAt(i) : ';';
                if (c == '[') depth++;
                else if (c == ']') depth--;
                else if ((c == ';') && (depth == 0)) {
                    String part = body.substring(start, i);
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        m.put(part.substring(0, eq), parseDenizen(part.substring(eq + 1)));
                    }
                    start = i + 1;
                }
            }
            return m;
        }
        return t;
    }

    @SuppressWarnings("unchecked")
    private static Object unwrap(Object o) {
        while ((o instanceof Map) && ((Map<String, Object>) o).containsKey("__value")) {
            o = ((Map<String, Object>) o).get("__value");
        }
        return o;
    }

    /**
     * Extract numeric value at path from a raw Denizen flag value
     * @return value, or NaN if missing/not numeric
     */
    @SuppressWarnings("unchecked")
    static double extractValue(String raw, String[] path) {
        Object o = unwrap(parseDenizen(raw));
        for (String seg : path) {
            if (!(o instanceof Map)) return Double.NaN;
            o = unwrap(((Map<String, Object>) o).get(seg));
        }
        if (o == null) return Double.NaN;
        String v = o.toString().trim();
        if (v.startsWith("d@")) v = v.substring(2);	// Duration
        if (v.endsWith("s")) v = v.substring(0, v.length() - 1);
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException nfx) {
            return Double.NaN;
        }
    }

    private double normalize(double v) {
        if (v <= min) return 0.0;
        if (v >= max) return 1.0;
        if ("linear".equals(scale)) {
            return (v - min) / (max - min);
        }
        if ("sqrt".equals(scale)) {
            return Math.sqrt((v - min) / (max - min));
        }
        return Math.log1p(v - min) / Math.log1p(max - min);
    }

    @Override
    public boolean isBiomeDataNeeded() {
        return base.isBiomeDataNeeded();
    }

    @Override
    public boolean isRawBiomeDataNeeded() {
        return base.isRawBiomeDataNeeded();
    }

    @Override
    public boolean isHightestBlockYDataNeeded() {
        return base.isHightestBlockYDataNeeded();
    }

    @Override
    public boolean isBlockTypeDataNeeded() {
        return true;
    }

    @Override
    public boolean isSkyLightLevelNeeded() {
        return base.isSkyLightLevelNeeded();
    }

    @Override
    public boolean isEmittedLightLevelNeeded() {
        return base.isEmittedLightLevelNeeded();
    }

    @Override
    public String getName() {
        return name;
    }

    private class OurShaderState implements HDShaderState {
        private final HDShaderState bs;
        private final HDMap map;
        private boolean hit;
        private double value;
        // Memo of last parsed raw value (adjacent rays nearly always hit the same chunk)
        private String lastRaw;
        private double lastVal = Double.NaN;

        private OurShaderState(HDShaderState bs, HDMap map) {
            this.bs = bs;
            this.map = map;
        }

        @Override
        public HDShader getShader() {
            return ChunkFlagHDShader.this;
        }

        @Override
        public HDMap getMap() {
            return map;
        }

        @Override
        public HDLighting getLighting() {
            return bs.getLighting();
        }

        @Override
        public void reset(HDPerspectiveState ps) {
            bs.reset(ps);
            hit = false;
            value = Double.NaN;
        }

        private double lookupValue(MapIterator mi) {
            String raw = mi.getChunkPDCValue(pdcKey);
            if (raw == null) return Double.NaN;
            if ((raw != lastRaw) && !raw.equals(lastRaw)) {
                lastRaw = raw;
                lastVal = extractValue(raw, path);
            }
            return lastVal;
        }

        @Override
        public boolean processBlock(HDPerspectiveState ps) {
            if (!hit && !ps.getBlockState().isAir()) {	// First visible block decides the chunk
                hit = true;
                value = lookupValue(ps.getMapIterator());
            }
            return bs.processBlock(ps);
        }

        @Override
        public void rayFinished(HDPerspectiveState ps) {
            bs.rayFinished(ps);
        }

        @Override
        public void getRayColor(Color c, int index) {
            bs.getRayColor(c, index);
            if (c.isTransparent()) return;
            double r = c.getRed(), g = c.getGreen(), b = c.getBlue();
            if (desaturate > 0.0) {
                double gray = (r * 0.30) + (g * 0.59) + (b * 0.11);
                r += (gray - r) * desaturate;
                g += (gray - g) * desaturate;
                b += (gray - b) * desaturate;
            }
            if (!Double.isNaN(value) && !(hideAtMin && (value <= min))) {
                double t = normalize(value);
                double a = opacityMin + ((opacityMax - opacityMin) * t);
                double hr = lowRGB[0] + ((highRGB[0] - lowRGB[0]) * t);
                double hg = lowRGB[1] + ((highRGB[1] - lowRGB[1]) * t);
                double hb = lowRGB[2] + ((highRGB[2] - lowRGB[2]) * t);
                r = (r * (1.0 - a)) + (hr * a);
                g = (g * (1.0 - a)) + (hg * a);
                b = (b * (1.0 - a)) + (hb * a);
            }
            c.setRGBA(clampc(r), clampc(g), clampc(b), c.getAlpha());
        }

        private int clampc(double v) {
            int i = (int) Math.round(v);
            return (i < 0) ? 0 : ((i > 255) ? 255 : i);
        }

        @Override
        public void cleanup() {
            bs.cleanup();
        }

        @Override
        public DynLongHashMap getCTMTextureCache() {
            return bs.getCTMTextureCache();
        }

        @Override
        public int[] getLightingTable() {
            return bs.getLightingTable();
        }

        @Override
        public void setLastBlockState(DynmapBlockState new_lastbs) {
            bs.setLastBlockState(new_lastbs);
        }
    }

    @Override
    public HDShaderState getStateInstance(HDMap map, MapChunkCache cache, MapIterator mapiter, int scale) {
        return new OurShaderState(base.getStateInstance(map, cache, mapiter, scale), map);
    }

    @Override
    public void addClientConfiguration(JSONObject mapObject) {
        s(mapObject, "shader", name);
    }

    @Override
    public void exportAsMaterialLibrary(DynmapCommandSender sender, OBJExport out) throws IOException {
        throw new IOException("Export unsupported");
    }

    @Override
    public String[] getCurrentBlockMaterials(DynmapBlockState blk, MapIterator mapiter, int[] txtidx, BlockStep[] steps) {
        return base.getCurrentBlockMaterials(blk, mapiter, txtidx, steps);
    }
}
