package com.arcticlauncher.client.looks;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TabListTest {
	private static final UUID SELF = UUID.fromString("069A79F4-44E9-4726-A5BE-FCA90E38AAF5");
	private static final UUID OTHER = UUID.fromString("00000000-0000-3000-0000-000000000002");

	@Test
	void wireFormatMatchesServerAndAlwaysIncludesSelfOnce() {
		assertEquals("V9shDTKWaCM=", TabList.encode(SELF, Collections.<UUID>emptyList()));
		assertEquals("V9shDTKWaCO2MC7xlQpmXg==", TabList.encode(SELF, Arrays.asList(OTHER, SELF, null, OTHER)));
		assertEquals("tjAu8ZUKZl5X2yENMpZoIw==", TabList.encode(OTHER, Collections.singletonList(SELF)));
	}

	@Test
	void truncationKeepsSelfAndTheSamePeersInAnyOrder() {
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < 400; i++) ids.add(new UUID(0, i));
		String expected = TabList.encode(SELF, ids.subList(0, 255));
		assertEquals(256 * 8, Base64.getDecoder().decode(expected).length);
		assertEquals(expected, TabList.encode(SELF, ids));
		Collections.reverse(ids);
		assertEquals(expected, TabList.encode(SELF, ids));
	}
}
