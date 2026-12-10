package com.arcticlauncher.client.feature;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A small offline language detector for chat lines (no network, a few KB): the script decides the
 * non-Latin languages (Hangul, kana, Han, Arabic, Devanagari …), and the Latin and Cyrillic ones are
 * scored by common words plus letters that only some languages use. Short or mixed text gets a low
 * confidence, and callers treat low confidence as "don't know".
 */
public final class LangDetect {
	/** At or above this the answer is trusted. */
	public static final float CONFIDENT = 0.7f;

	public static final class Result {
		/** A language code ("en", "de", "zh" …), or "" when nothing fits. */
		public final String code;
		/** 0..1. */
		public final float confidence;

		Result(String code, float confidence) {
			this.code = code;
			this.confidence = confidence;
		}

		public boolean confident() {
			return !code.isEmpty() && confidence >= CONFIDENT;
		}
	}

	private static final Result UNKNOWN = new Result("", 0f);

	private static final Map<String, Set<String>> WORDS = new HashMap<String, Set<String>>();
	/** Letters (and the language they point at) that are rare outside it. */
	private static final Map<Character, String> MARKS = new HashMap<Character, String>();

	private static void words(String lang, String list) {
		WORDS.put(lang, new HashSet<String>(java.util.Arrays.asList(list.split(" "))));
	}

	private static void marks(String lang, String letters) {
		for (char c : letters.toCharArray()) MARKS.put(c, lang);
	}

	static {
		words("en", "the and is are was you your that this with for not have but what just with from they will would can't don't i'm it's "
				+ "there when who how why where been has had does did want need get got going good thanks please yes");
		words("de", "der die das und ist nicht ich du sie wir ihr ein eine einen mit für auf den dem des von zu im auch aber wie was wo "
				+ "kann habe hast bin bist sind war noch nur schon mal doch dass wenn oder hallo danke bitte ja nein");
		words("fr", "le la les des est une un et pas que qui je tu il elle nous vous ils dans pour sur avec mais ou où ce cette ça "
				+ "suis es sont être avoir fait très bien oui non merci bonjour salut c'est j'ai n'est qu'il");
		words("es", "el la los las es una un y no que de en por con para se lo su pero como más muy yo tú él ella nosotros "
				+ "está estoy eres son soy tengo hay esto esta ese esa hola gracias sí también ahora bueno");
		words("pt", "o a os as é uma um e não que de em por com para se do da dos das mas como mais muito eu tu ele ela nós "
				+ "está estou são tenho tem isso isto esta olá obrigado obrigada sim também agora você vocês");
		words("it", "il lo la gli le è una un e non che di in per con si ma come più molto io tu lui lei noi "
				+ "sono ho hai questo questa ciao grazie sì anche ora bene dei della delle del");
		words("nl", "de het een en is niet dat die ik je jij hij zij wij jullie van op te met voor maar ook als dan nog "
				+ "wel geen ben bent zijn heb hebt hallo dank bedankt alsjeblieft ja nee");
		words("pl", "i w nie na to jest się z że do jak ale co ja ty on ona my wy po tak tylko jeszcze już czy bardzo "
				+ "cześć dzięki proszę tak nie mam masz jestem");
		words("tr", "bir ve bu da de için ile ne ben sen o biz siz çok daha var yok ama gibi mi mı değil evet hayır merhaba "
				+ "selam teşekkürler lütfen nasıl neden şimdi tamam");
		words("sv", "och det att i en jag du han hon vi ni de är inte som på för med har till men om så av kan hej tack "
				+ "snälla ja nej mycket också nu");
		words("cs", "a je to se na že v ne s z do jako ale co já ty on ona my vy tak jen už také velmi ahoj děkuji prosím "
				+ "ano ne mám máš jsem jsi");
		words("id", "yang dan di ini itu dengan untuk tidak dari ke ada saya kamu dia kami kita mereka bisa akan juga sudah "
				+ "atau tapi halo terima kasih tolong ya enggak gak banget");
		words("ru", "и в не на я что он с как это но они мы вы по все так его из за то же бы для от до уже или ещё "
				+ "привет спасибо пожалуйста да нет очень тоже сейчас");
		words("uk", "і в не на я що він з як це але вони ми ви по всі так його із за то ж би для від до вже або ще "
				+ "привіт дякую будь ласка так ні дуже теж зараз");
		marks("de", "ßäöü");
		marks("es", "ñ¿¡");
		marks("pt", "ãõ");
		marks("pl", "łąęśćźżń");
		marks("tr", "ğışİ");
		marks("cs", "řěůťďň");
		marks("sv", "å");
		marks("vi", "ơưđạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữự");
		marks("ru", "ыэъё");
		marks("uk", "іїєґ");
	}

	private LangDetect() {}

	/** The most likely language of {@code text}; low confidence when it's short, mixed or unlike any known one. */
	public static Result detect(String text) {
		if (text == null) return UNKNOWN;
		String t = text.replace('’', '\'').toLowerCase(Locale.ROOT);
		int latin = 0, cyrillic = 0, han = 0, kana = 0, hangul = 0, arabic = 0, deva = 0, other = 0, persian = 0;
		int letters = 0;
		StringBuilder cleaned = new StringBuilder(t.length());
		for (String token : t.split("\\s+")) {
			// Links, @mentions, #tags and commands are not language.
			if (token.startsWith("http") || token.startsWith("www.") || token.startsWith("@") || token.startsWith("#")
					|| token.startsWith("/")) continue;
			cleaned.append(token).append(' ');
		}
		String s = cleaned.toString();
		for (int i = 0; i < s.length(); ) {
			int cp = s.codePointAt(i);
			i += Character.charCount(cp);
			if (!Character.isLetter(cp)) continue;
			letters++;
			Character.UnicodeScript script = Character.UnicodeScript.of(cp);
			switch (script) {
				case LATIN: latin++; break;
				case CYRILLIC: cyrillic++; break;
				case HAN: han++; break;
				case HIRAGANA: case KATAKANA: kana++; break;
				case HANGUL: hangul++; break;
				case ARABIC:
					arabic++;
					if (cp == 0x67E || cp == 0x686 || cp == 0x698 || cp == 0x6AF) persian++;
					break;
				case DEVANAGARI: deva++; break;
				default: other++;
			}
		}
		if (letters == 0) return UNKNOWN;
		// Scripts whose language the letters give away.
		if (hangul * 10 >= letters * 6) return new Result("ko", 0.95f);
		if (kana > 0 && (kana + han) * 10 >= letters * 6) return new Result("ja", 0.95f);
		if (han * 10 >= letters * 6) return new Result("zh", 0.9f);
		if (arabic * 10 >= letters * 6) return new Result(persian > 0 ? "fa" : "ar", 0.85f);
		if (deva * 10 >= letters * 6) return new Result("hi", 0.8f);
		if (other * 10 >= letters * 6) return UNKNOWN;
		boolean cyr = cyrillic * 10 >= letters * 6;
		if (!cyr && latin * 10 < letters * 6) return UNKNOWN;
		return score(s, cyr);
	}

	private static Result score(String s, boolean cyrillic) {
		Map<String, Integer> points = new HashMap<String, Integer>();
		String[] tokens = s.split("[^\\p{L}']+");
		for (String w : tokens) {
			if (w.isEmpty()) continue;
			for (Map.Entry<String, Set<String>> e : WORDS.entrySet()) {
				if (isCyrillicLang(e.getKey()) == cyrillic && e.getValue().contains(w)) add(points, e.getKey(), 1);
			}
		}
		for (int i = 0; i < s.length(); i++) {
			String lang = MARKS.get(s.charAt(i));
			if (lang != null && isCyrillicLang(lang) == cyrillic) add(points, lang, 2);
		}
		String best = "";
		int top = 0, second = 0;
		for (Map.Entry<String, Integer> e : points.entrySet()) {
			if (e.getValue() > top) {
				second = top;
				top = e.getValue();
				best = e.getKey();
			} else if (e.getValue() > second) {
				second = e.getValue();
			}
		}
		if (top < 2 || top < second * 2) return new Result(best, 0.4f);
		return new Result(best, Math.min(0.97f, 0.8f + 0.05f * (top - second)));
	}

	private static boolean isCyrillicLang(String lang) {
		return lang.equals("ru") || lang.equals("uk");
	}

	private static void add(Map<String, Integer> m, String lang, int n) {
		Integer old = m.get(lang);
		m.put(lang, (old == null ? 0 : old) + n);
	}

	/** Whether {@code code} (a Google target like "de" or "zh-CN") is the language the detector found. */
	public static boolean sameLanguage(String detected, String target) {
		if (detected == null || target == null || detected.isEmpty()) return false;
		String a = detected.toLowerCase(Locale.ROOT), b = target.toLowerCase(Locale.ROOT);
		int cut = b.indexOf('-');
		if (cut > 0) b = b.substring(0, cut);
		return a.equals(b);
	}

	/** True only when the text is confidently written in the {@code target} language. */
	public static boolean isLanguage(String text, String target) {
		Result r = detect(text);
		return r.confident() && sameLanguage(r.code, target);
	}
}
