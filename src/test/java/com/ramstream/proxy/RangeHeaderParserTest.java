package com.ramstream.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.ramstream.proxy.LoopbackProxyData.HttpByteRange;
import com.ramstream.proxy.LoopbackProxyData.RangeParseResult;
import org.junit.jupiter.api.Test;

class RangeHeaderParserTest {

    @Test
    void returnsFullWhenHeaderMissingOrBlank() {
        assertInstanceOf(RangeParseResult.Full.class, RangeHeaderParser.parse(null, 100));
        assertInstanceOf(RangeParseResult.Full.class, RangeHeaderParser.parse("   ", 100));
    }

    @Test
    void parsesBoundedAndOpenEndedRanges() {
        var bounded = assertInstanceOf(RangeParseResult.Partial.class, RangeHeaderParser.parse("bytes=10-19", 100));
        assertEquals(new HttpByteRange(10, 19), bounded.range());

        var clamped = assertInstanceOf(RangeParseResult.Partial.class, RangeHeaderParser.parse("bytes=90-500", 100));
        assertEquals(new HttpByteRange(90, 99), clamped.range());

        var openEnded = assertInstanceOf(RangeParseResult.Partial.class, RangeHeaderParser.parse("bytes=25-", 100));
        assertEquals(new HttpByteRange(25, 99), openEnded.range());
    }

    @Test
    void parsesSuffixRanges() {
        var suffix = assertInstanceOf(RangeParseResult.Partial.class, RangeHeaderParser.parse("bytes=-16", 100));
        assertEquals(new HttpByteRange(84, 99), suffix.range());

        var oversized = assertInstanceOf(RangeParseResult.Partial.class, RangeHeaderParser.parse("bytes=-500", 100));
        assertEquals(new HttpByteRange(0, 99), oversized.range());

        assertInstanceOf(RangeParseResult.Unsatisfiable.class, RangeHeaderParser.parse("bytes=-0", 100));
    }

    @Test
    void rejectsUnsatisfiableAndInvalidRanges() {
        assertInstanceOf(RangeParseResult.Unsatisfiable.class, RangeHeaderParser.parse("bytes=100-", 100));
        assertInstanceOf(RangeParseResult.Unsatisfiable.class, RangeHeaderParser.parse("bytes=0-10", 0));
        assertInstanceOf(RangeParseResult.Invalid.class, RangeHeaderParser.parse("items=0-10", 100));
        assertInstanceOf(RangeParseResult.Invalid.class, RangeHeaderParser.parse("bytes=50-10", 100));
        assertInstanceOf(RangeParseResult.Invalid.class, RangeHeaderParser.parse("bytes=-", 100));
        assertInstanceOf(RangeParseResult.Full.class, RangeHeaderParser.parse("bytes=0-1, 5-6", 100));
    }
}
