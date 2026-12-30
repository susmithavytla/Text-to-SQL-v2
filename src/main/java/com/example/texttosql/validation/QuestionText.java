package com.example.texttosql.validation;

import java.time.LocalDate;
import java.time.Month;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Shared calendar and literal parsing for cache matching and intent checks. */
public final class QuestionText {
    private static final Map<String, Month> NAMES = monthNames();

    private static Map<String, Month> monthNames() {
        Map<String, Month> result = new HashMap<>();
        for (var month : Month.values())
            for (var style : List.of(TextStyle.FULL, TextStyle.SHORT)) {
                result.put(
                        month.getDisplayName(style, Locale.ENGLISH).toLowerCase(Locale.ROOT),
                        month);
            }
        return Map.copyOf(result);
    }

    private static final String MONTHS = String.join("|", NAMES.keySet());
    private static final Pattern MONTH_YEAR =
            Pattern.compile("\\b(" + MONTHS + ") ([0-9]{4})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIMPLE_PERIOD =
            Pattern.compile("(?i)\\b(?:(last|previous|this|current) month"
                    + "|(?:in|for|during) (?:the year )?([12][0-9]{3})(?![-/]))\\b");
    private static final Pattern OTHER_PERIOD =
            Pattern.compile(
                    "\\b(?:"
                            + MONTHS
                            + "|[0-9]{4}|vs|versus|compar(?:e|ed|ing|ison)|between|since|through|until|before|after|onwards?|later|earlier|as"
                            + " of|up to|starting|ending|"
                            + "days?|weeks?|half|today|tomorrow|yesterday|last|next|previous|prior)\\b");
    private static final Pattern TIME_CUE =
            Pattern.compile("(?iu)\\b(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|today|yesterday|tomorrow"
                    + "|(?:last|previous|next|this|current|prior) (?:day|week|month|quarter|year))\\b");
    private static final Pattern DAY_PREFIX =
            Pattern.compile("\\b[0-9]{1,2}(?:st|nd|rd|th)?(?: of)? $");
    private static final Pattern LITERALS =
            Pattern.compile(
                    "[-+−]?\\p{Nd}+(?:[.,:/-]\\p{Nd}+)*|[<>=!%≤≥≠]+|n['’]t\\b|\\b(?:"
                            + MONTHS
                            + "|today|yesterday|tomorrow|last|next|previous|current|before|after|since|until|"
                            + "without|no|not|never|except|excluding|exclude|above|below|less|more|under|"
                            + "over|only|distinct|maximum|minimum|highest|lowest|top|bottom)\\b");

    private QuestionText() {}

    public record CalendarMonth(String canonical, YearMonth value) {}

    public record DateWindow(LocalDate from, LocalDate until) {}

    /** Check a single calendar period against the same UTC date that the model received. */
    public static DateWindow window(String text, LocalDate today) {
        var explicit = month(text);
        if (explicit != null) {
            var start = explicit.value().atDay(1);
            return new DateWindow(start, start.plusMonths(1));
        }
        var match = SIMPLE_PERIOD.matcher(text.toLowerCase(Locale.ROOT));
        if (!match.find()) return null;
        var rest = text.substring(0, match.start()) + " " + text.substring(match.end());
        if (OTHER_PERIOD.matcher(rest.toLowerCase(Locale.ROOT)).find()
                || SIMPLE_PERIOD.matcher(rest).find()) return null;
        if (match.group(2) != null) {
            var start = LocalDate.of(Integer.parseInt(match.group(2)), 1, 1);
            return new DateWindow(start, start.plusYears(1));
        }
        var start = today.withDayOfMonth(1);
        if (List.of("last", "previous").contains(match.group(1))) start = start.minusMonths(1);
        return new DateWindow(start, start.plusMonths(1));
    }

    /** Complex periods can be hard to verify, but an unrestricted total cannot answer them. */
    public static boolean mentionsPeriod(String text) {
        return TIME_CUE.matcher(text).find()
                || MONTH_YEAR.matcher(text).find()
                || SIMPLE_PERIOD.matcher(text).find();
    }

    public static CalendarMonth month(String text) {
        var explicit = MONTH_YEAR.matcher(text);
        if (!explicit.find()) return null;
        String prefix = text.substring(0, explicit.start());
        String suffix = text.substring(explicit.end());
        // Leave multi-period comparisons, relative intervals and point-in-time questions alone.
        if (DAY_PREFIX.matcher(prefix.toLowerCase(Locale.ROOT)).find()
                || OTHER_PERIOD.matcher((prefix + " " + suffix).toLowerCase(Locale.ROOT)).find())
            return null;
        Month month = NAMES.get(explicit.group(1).toLowerCase(Locale.ROOT));
        YearMonth value = YearMonth.of(Integer.parseInt(explicit.group(2)), month);
        return new CalendarMonth(
                prefix
                        + month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
                        + " "
                        + explicit.group(2)
                        + suffix,
                value);
    }

    public static List<String> literals(String normalizedQuestion) {
        return LITERALS.matcher(normalizedQuestion.toLowerCase(Locale.ROOT))
                .results()
                .map(match -> match.group())
                .toList();
    }
}
