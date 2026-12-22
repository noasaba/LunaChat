# Versioning and compatibility

The independently managed versions are:

| Surface | Current | Rule |
| --- | --- | --- |
| Product/plugins | `4.0.37-SNAPSHOT` | SemVer; Paper/Velocity released together |
| Public Integration API | `1.4.0` | SemVer and binary compatibility within a major |
| LCN wire | `16` | exact match; mixed incompatible versions fail closed |
| Velocity network config | `2` | sequential, line-preserving migration; reject future version |
| Velocity channel data | `2` | machine-managed state migration; reject future schema |
| Velocity membership data | `1` (`LCM1`) | binary machine state; fail closed on corruption |
| Paper config/data | `1` | independent from Velocity config and data schemas |

The API artifact is independently compilable and has no platform dependencies.
Before releasing an API minor/patch, CI must compare its public signatures
against the latest release (japicmp or equivalent) and run
`lunachat-api-testkit` against standalone and network authorities. Removing or
changing a public method/type requires a new API major. Additive enum values
must be treated as a compatibility-sensitive change and documented.

API `1.2.0` adds `SourceLanguageDetector.detect(String)`, a deterministic,
local-only best-effort recognizer for common English and Japanese chat. It
returns an empty result for unsupported or ambiguous text and makes no provider
or network request. Integrations may reuse it before publishing a message with
source-language metadata; callers must preserve the original text when no
language is detected.

API `1.3.0` adds `AcceptedMessageContext` and
`MessageGateway.observeAcceptedMessageContexts(Consumer)`. Existing message
observers remain supported. Contexts carry the accepted message, source
language, and immutable precomputed translations keyed by target language.

API `1.4.0` adds an optional `updateExternalTranslationDemand` signal. Bridge
integrations can declare target languages for stable channel IDs, and Paper
translates outbound variants only for channels with an active demand. Older
integrations that do not send this signal continue to relay original text.
Wire 15 transports the authenticated external-translation demand snapshot from
Velocity to Paper. Wire 16 adds empty `PRIVATE_REQUEST` frames for opening
`/tell` reply state without sending a message; Paper and Velocity must upgrade
together for that behavior.

Plugin metadata and Paper artifact version come from Maven filtering. Do not
hand-edit a second Paper version. LCN1's magic (`LCN1`) and wire number are not
shared with LunaBridge. A wire break increments the number and documents an
upgrade order; silent downgrade is prohibited.

The Paper SQLite translation cache stores only successful provider responses.
Each exact source/language/provider/model/prompt key must produce the same
successful translation twice before it is reused. Existing cache rows migrate
as one observation and are revalidated on their next use; provider failures do
not alter confirmation counts.

Legacy LunaChat public packages and existing Google IME/external APIs are
retained. Migration to the Integration API is opt-in and additive.
