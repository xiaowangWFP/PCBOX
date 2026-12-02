package com.phoneconsole.client.net;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ChannelStoreTest {

    @Test
    public void channel_endpointAndLabelFallbacks() {
        ChannelStore.Channel named = new ChannelStore.Channel("  办公室PC  ", "192.168.1.8", 8500);
        assertEquals("ws://192.168.1.8:8500", named.endpoint());
        assertEquals("办公室PC · 192.168.1.8:8500", named.label());

        ChannelStore.Channel unnamed = new ChannelStore.Channel("   ", "127.0.0.1", 8500);
        assertEquals("127.0.0.1 · 127.0.0.1:8500", unnamed.label());
    }

    @Test
    public void jsonRoundTrip_filtersInvalidEntriesAndHandlesCorruption() {
        List<ChannelStore.Channel> input = Arrays.asList(
                new ChannelStore.Channel("USB", "127.0.0.1", 8500),
                new ChannelStore.Channel("Home", "192.168.50.2", 8501),
                new ChannelStore.Channel("InvalidPort", "192.168.50.3", 0),
                new ChannelStore.Channel("EmptyHost", "   ", 8500),
                null
        );
        String json = ChannelStore.toChannelsJson(input);
        List<ChannelStore.Channel> parsed = ChannelStore.parseChannelsJson(json);

        assertEquals(2, parsed.size());
        assertEquals("127.0.0.1", parsed.get(0).host);
        assertEquals(8501, parsed.get(1).port);

        assertTrue(ChannelStore.parseChannelsJson("").isEmpty());
        assertTrue(ChannelStore.parseChannelsJson("{bad json").isEmpty());
    }
}
