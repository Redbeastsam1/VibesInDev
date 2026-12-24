package dev.redbeastsam.vibesindev.recommendation;

import java.util.Collection;
import java.util.regex.Pattern;

/** Explicit style tags can help with new discoveries before audio is available. */
record Mood(int intensity, int valence) {
  private static final Pattern CALM = tags("ambient|chill(?:out)?|mellow|soft|dream pop|acoustic|unplugged|stripped|lo[- ]?fi|lullaby|relaxing");
  private static final Pattern DRIVING = tags("energetic|hardstyle|hardcore|thrash|drum and bass|high energy|workout|club|rave");
  private static final Pattern SOMBER = tags("sad|melanchol(?:y|ic)|somber|heartbreak|gloomy");
  private static final Pattern BRIGHT = tags("happy|joyful|cheerful|uplifting|euphoric|feel[- ]good");
  // Only use arrangement labels in titles. Ordinary song names are poor mood evidence.
  private static final Pattern ARRANGEMENT = Pattern.compile(
      "(?i)(?:\\(|\\[| - )\\s*(acoustic|unplugged|stripped|club|sad|happy)\\b|\\b(unplugged|acoustic version)$");

  private static Pattern tags(String words) {
    return Pattern.compile("(?i)\\b(?:" + words + ")\\b");
  }

  static Mood from(String title, Collection<String> genres) {
    String tags = String.join(" ", genres);
    int intensity = axis(tags, CALM, DRIVING);
    int valence = axis(tags, SOMBER, BRIGHT);
    if (title != null) {
      var label = ARRANGEMENT.matcher(title);
      if (label.find()) {
        int arrangement = axis(label.group(), CALM, DRIVING);
        int tone = axis(label.group(), SOMBER, BRIGHT);
        if (arrangement != 0) intensity = arrangement;
        if (tone != 0) valence = tone;
      }
    }
    return new Mood(intensity, valence);
  }

  private static int axis(String text, Pattern negative, Pattern positive) {
    return Boolean.compare(positive.matcher(text).find(), negative.matcher(text).find());
  }

  Double match(Mood other, Double activityMatch) {
    int pace = intensity * other.intensity;
    int tone = valence * other.valence;
    if (pace == 0 && tone == 0) return activityMatch;
    // Tags are weaker than measured activity. Avoid inferring happiness from loudness.
    double tags = 0.5 + 0.3 * (pace + tone) / (Math.abs(pace) + Math.abs(tone));
    return activityMatch == null ? tags : 0.6 * activityMatch + 0.4 * tags;
  }
}
