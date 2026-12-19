package dev.minefriend.tts;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts standalone Arabic numerals, decimals, negatives, and percentages into
 * spoken Russian words so local Piper voices pronounce numbers naturally.
 */
public final class RussianNumeralNormalizer {

    private static final Pattern NUMBER_TOKEN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])(?<!\\d\\.)(?<![\\p{L}]-)(-)?(\\d{1,9})(?:([.,])(\\d{1,2}))?(%)?(?![\\p{L}\\p{N}_])(?!\\.\\d)(?!,\\d)"
    );

    private static final String[] UNITS_MASC = {
            "", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять"
    };
    private static final String[] UNITS_FEM = {
            "", "одна", "две", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять"
    };
    private static final String[] TEENS = {
            "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать",
            "пятнадцать", "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать"
    };
    private static final String[] TENS = {
            "", "", "двадцать", "тридцать", "сорок", "пятьдесят",
            "шестьдесят", "семьдесят", "восемьдесят", "девяносто"
    };
    private static final String[] HUNDREDS = {
            "", "сто", "двести", "триста", "четыреста", "пятьсот",
            "шестьсот", "семьсот", "восемьсот", "девятьсот"
    };

    private RussianNumeralNormalizer() {
    }

    public static boolean shouldApply(String text, String voice) {
        if (text == null || text.isBlank()) {
            return false;
        }
        boolean hasDigit = false;
        boolean hasCyrillic = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                hasDigit = true;
            } else if (c >= '\u0400' && c <= '\u04FF') {
                hasCyrillic = true;
            }
            if (hasDigit && hasCyrillic) {
                return true;
            }
        }
        if (!hasDigit) {
            return false;
        }
        return voice != null && voice.trim().toLowerCase(Locale.ROOT).startsWith("ru");
    }

    public static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        Matcher m = NUMBER_TOKEN.matcher(text);
        if (!m.find()) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length() + 32);
        int lastEnd = 0;
        do {
            String sign = m.group(1);
            String intPart = m.group(2);
            String fracPart = m.group(4);
            String percent = m.group(5);

            // Preserve zero-padded codes (e.g. 07, 001) as literal tokens
            if (intPart.length() > 1 && intPart.charAt(0) == '0') {
                continue;
            }

            sb.append(text, lastEnd, m.start());
            sb.append(formatToken(sign != null, intPart, fracPart, percent != null));
            lastEnd = m.end();
        } while (m.find());

        if (lastEnd == 0) {
            return text;
        }
        sb.append(text, lastEnd, text.length());
        return sb.toString();
    }

    private static String formatToken(boolean negative, String intPart, String fracPart, boolean isPercent) {
        int whole = Integer.parseInt(intPart);
        StringBuilder out = new StringBuilder();
        if (negative) {
            out.append("минус ");
        }
        if (fracPart == null) {
            out.append(integerToRussian(whole, false));
            if (isPercent) {
                out.append(' ').append(pluralWord(whole, "процент", "процента", "процентов"));
            }
            return out.toString();
        }

        int fracValue = Integer.parseInt(fracPart);
        out.append(integerToRussian(whole, true)).append(' ');
        out.append(pluralWord(whole, "целая", "целых", "целых")).append(' ');
        out.append(integerToRussian(fracValue, true)).append(' ');
        if (fracPart.length() == 1) {
            out.append(pluralWord(fracValue, "десятая", "десятых", "десятых"));
        } else {
            out.append(pluralWord(fracValue, "сотая", "сотых", "сотых"));
        }
        if (isPercent) {
            out.append(" процента");
        }
        return out.toString();
    }

    static String integerToRussian(int value, boolean feminineUnits) {
        if (value == 0) {
            return "ноль";
        }
        StringBuilder out = new StringBuilder();
        int millions = value / 1_000_000;
        int thousands = (value / 1_000) % 1_000;
        int remainder = value % 1_000;

        if (millions > 0) {
            appendTriad(out, millions, false);
            appendWord(out, pluralWord(millions, "миллион", "миллиона", "миллионов"));
        }
        if (thousands > 0) {
            appendTriad(out, thousands, true);
            appendWord(out, pluralWord(thousands, "тысяча", "тысячи", "тысяч"));
        }
        if (remainder > 0) {
            appendTriad(out, remainder, feminineUnits);
        }
        return out.toString();
    }

    private static void appendTriad(StringBuilder out, int triad, boolean feminineUnits) {
        int h = triad / 100;
        int rem = triad % 100;
        if (h > 0) {
            appendWord(out, HUNDREDS[h]);
        }
        if (rem >= 10 && rem < 20) {
            appendWord(out, TEENS[rem - 10]);
            return;
        }
        int t = rem / 10;
        int u = rem % 10;
        if (t > 0) {
            appendWord(out, TENS[t]);
        }
        if (u > 0) {
            appendWord(out, feminineUnits ? UNITS_FEM[u] : UNITS_MASC[u]);
        }
    }

    private static void appendWord(StringBuilder out, String word) {
        if (out.length() > 0) {
            out.append(' ');
        }
        out.append(word);
    }

    private static String pluralWord(int number, String one, String few, String many) {
        int mod100 = Math.abs(number) % 100;
        int mod10 = mod100 % 10;
        if (mod100 >= 11 && mod100 <= 14) {
            return many;
        }
        if (mod10 == 1) {
            return one;
        }
        if (mod10 >= 2 && mod10 <= 4) {
            return few;
        }
        return many;
    }
}
