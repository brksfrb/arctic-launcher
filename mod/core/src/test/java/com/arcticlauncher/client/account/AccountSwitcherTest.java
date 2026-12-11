package com.arcticlauncher.client.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arcticlauncher.client.Lang;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.Session;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AccountSwitcherTest {
	@Test
	void renewalSkipsTheBridgeForAnOfflinePlayer() {
		Platform offline = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
				new Class<?>[] {Platform.class}, (proxy, method, args) -> {
					if ("offlineSession".equals(method.getName())) {
						return true;
					}
					throw new AssertionError("offline renewal called " + method.getName());
				});
		assertFalse(new AccountSwitcher(offline, 1, "", 0, false).renewSession());
	}

	@Test
	void onlySignedOutProfilesCanAddAnOfflineAccount(@TempDir Path config) throws Exception {
		Path file = config.resolve("arctic-session.json");
		for (String json : new String[] {"{}", "{\"arctic_signed_in\":false}"}) {
			Files.write(file, json.getBytes(StandardCharsets.UTF_8));
			assertTrue(new AccountSwitcher(null, 0, null, 0, Session.read(config.toFile()).arcticSignedIn).canAddOffline());
		}
		Files.write(file, "{\"arctic_signed_in\":true}".getBytes(StandardCharsets.UTF_8));
		assertFalse(new AccountSwitcher(null, 0, null, 0, Session.read(config.toFile()).arcticSignedIn).canAddOffline());
	}

	@Test
	void offlineAddConflictReportsSignInAndClosesTheOfflineForm() {
		AccountSwitcher switcher = new AccountSwitcher(null, 0, null, 0, false);
		switcher.offlineAddRefused(400);
		assertTrue(switcher.canAddOffline());
		assertEquals(Lang.t("social.couldnt_add_it_a_name_is_1_16_letters_digits"), switcher.status());

		switcher.offlineAddRefused(409);
		assertFalse(switcher.canAddOffline());
		assertEquals(Lang.t("social.signed_in_add_names_in_launcher"), switcher.status());
	}

	@Test
	void onlyMicrosoftSessionsWithAUsableTokenCanBeRenewed() {
		assertFalse(AccountSwitcher.renewableSession("legacy", "tok"));
		assertFalse(AccountSwitcher.renewableSession("legacy", "0"));
		assertFalse(AccountSwitcher.renewableSession("msa", "0"));
		assertFalse(AccountSwitcher.renewableSession("msa", ""));
		assertFalse(AccountSwitcher.renewableSession("msa", null));
		assertTrue(AccountSwitcher.renewableSession("msa", "tok"));
	}
}
