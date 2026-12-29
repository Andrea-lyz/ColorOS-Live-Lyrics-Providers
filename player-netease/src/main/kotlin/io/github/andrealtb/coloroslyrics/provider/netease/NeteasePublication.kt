/*
 * Copyright 2026 Proify, Tomakino, Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.netease

import io.github.andrealtb.coloroslyrics.provider.core.model.LyricDocument
import io.github.andrealtb.coloroslyrics.provider.core.model.TrackIdentity

data class NeteasePublication(
    val track: TrackIdentity,
    val document: LyricDocument,
    val generation: Long,
    val captureOrigin: String,
    val payloadMode: NeteasePayloadMode
)
