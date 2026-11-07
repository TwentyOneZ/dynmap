package org.dynmap.hdmap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ChunkFlagHDShaderTest {
    private static final String POOL = "map@[__value=map@[black=map@[__value=171];white=map@[__value=175];red=map@[__value=104];blue=map@[__value=202];green=map@[__value=396];yellow=map@[__value=111]]]";

    @Test
    public void extractsNestedColor() {
        assertEquals(396.0, ChunkFlagHDShader.extractValue(POOL, new String[] { "green" }), 0.0);
        assertEquals(171.0, ChunkFlagHDShader.extractValue(POOL, new String[] { "black" }), 0.0);
    }

    @Test
    public void extractsScalar() {
        assertEquals(0.7678, ChunkFlagHDShader.extractValue("map@[__value=0.7678]", new String[0]), 1e-9);
        assertEquals(-1.0, ChunkFlagHDShader.extractValue("map@[__value=-1]", new String[0]), 0.0);
    }

    @Test
    public void missingOrNonNumericIsNaN() {
        assertTrue(Double.isNaN(ChunkFlagHDShader.extractValue(POOL, new String[] { "purple" })));
        assertTrue(Double.isNaN(ChunkFlagHDShader.extractValue("map@[__value=li@]", new String[0])));
        assertTrue(Double.isNaN(ChunkFlagHDShader.extractValue(POOL, new String[0])));
    }
}
