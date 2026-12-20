# MeTube

Independent Android YouTube client with Vietnamese subtitle translation and dubbing.

## Project constraints

- Target device baseline: Redmi Note 11, Android 14, 4 GB RAM.
- Preserve the already-designed Liquid Glass UI; this repository starts with the subtitle core and does not replace the UI.
- Keep YouTube core and dubbing engine separated behind Kotlin interfaces.
- Do not initialize translation, ASR, or TTS models during ordinary browsing or video playback.
- Run at most one heavyweight AI task at a time; playback has priority.
- Prefer available YouTube captions with timestamps. ASR is a fallback only when an accessible audio source exists.
- No paid API is required by default. A Google AI subscription is not assumed to include Gemini API quota.

## Source and license boundary

MeTube is a separate project. LibreTube and TA-LiveDub are reference/source projects, not destination repositories. Any copied or derived code must retain the applicable license obligations. Third-party libraries, models, and voices must be reviewed under their own licenses before distribution.

## Current implementation

The first implementation slice is a pure Kotlin subtitle identity adapter in `subtitle-core`. It has a locked seven-field output contract and regression tests T01–T15.

### Subtitle identity contract

- `canonicalTrackId`: stable identity derived from video, language, caption kind, format, and the best available track discriminator.
- `runtimeTrackId`: session-safe identity; only later duplicates receive a suffix.
- `collisionResolved`: true only for later entries that collide in the current conversion.
- `sourceTrackId`: original provider identifier, if present.
- `sourceUrl`: original source URL, if present.
- `isAutoTranslated`: explicit provider metadata only; never inferred from manual/ASR.
- `sourceFormat`: normalized format, or `UNKNOWN` when absent.

Discriminator priority: genuine provider-native track ID, normalized source URL, normalized display name. URL normalization keeps path and stable query parameters, drops the host, and removes `pot`, `sig`, `expire`, `tlang`, and `token`.

A synthesized extractor ID such as language + format must not be passed as a genuine provider-native ID if it is not unique. Exact duplicate metadata cannot be made independently stable across separate fetches; the adapter reports that collision and disambiguates only the later runtime entry without renumbering prior IDs.

## Build

Requires JDK 17 and Gradle. Run:

```bash
gradle :subtitle-core:test
```

The Android application module and extractor integration are intentionally separate follow-up slices; no APK build is claimed by this initial commit.
