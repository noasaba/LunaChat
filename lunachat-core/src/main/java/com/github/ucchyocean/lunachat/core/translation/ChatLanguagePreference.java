package com.github.ucchyocean.lunachat.core.translation;

import java.util.Objects;

/** Recipient language selection; CLIENT means use the player's current locale. */
public sealed interface ChatLanguagePreference permits ChatLanguagePreference.Client,
        ChatLanguagePreference.Fixed {
    Client CLIENT = new Client();

    record Client() implements ChatLanguagePreference {}

    record Fixed(LanguageTag language) implements ChatLanguagePreference {
        public Fixed { Objects.requireNonNull(language, "language"); }
    }
}
