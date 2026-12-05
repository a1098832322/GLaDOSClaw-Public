package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.providers.StreamEvent.EventType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PetActivityTest {
    @Test void mapsOnlyBoundedVisualActivities() {
        assertEquals("tool", ChatHandler.petActivityFor(EventType.TOOL_START));
        assertEquals("thinking", ChatHandler.petActivityFor(EventType.TOOL_END));
        assertEquals("collaborating", ChatHandler.petActivityFor(EventType.SUBAGENT_CONTENT));
        assertEquals("responding", ChatHandler.petActivityFor(EventType.CONTENT));
        assertEquals("media", ChatHandler.petActivityFor(EventType.IMAGE_PROGRESS));
        assertEquals("retrying", ChatHandler.petActivityFor(EventType.STREAM_RETRY));
        assertEquals("interrupted", ChatHandler.petActivityFor(EventType.STREAM_INTERRUPTED));
        assertNull(ChatHandler.petActivityFor(EventType.TOKEN_USAGE));
        assertNull(ChatHandler.petActivityFor(EventType.REASONING_INFO));
    }
}
