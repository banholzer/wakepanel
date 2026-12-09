# Third-party code and models in WakePanel

WakePanel itself is under the AGPL-3.0 (see [LICENSE](LICENSE)). The parts
below come from other projects and keep their own licenses. Libraries pulled
in as Gradle dependencies (AndroidX, Kotlin, LiteRT, …) carry their licenses
in their own packages.

## Wake word models "Hey Jarvis", "Okay Nabu", "Hey Mycroft"

`app/src/main/assets/wake/*.tflite` and their `.json` manifests, from the
[ESPHome micro_wake_word model collection](https://github.com/esphome/micro-wake-word-models)
(trained with [microWakeWord](https://github.com/kahrendt/microWakeWord) by
Kevin Ahrendt). Apache License 2.0; its NOTICE is
[`app/src/main/assets/wake/NOTICE`](app/src/main/assets/wake/NOTICE):

> ESPHome micro_wake_word Model Collection
> Copyright 2024-2026 Open Home Foundation
>
> Wake word names may refer to products, services, or characters owned by
> third parties. Those names are used only to identify what each model
> detects. No affiliation with or endorsement by their owners is claimed, and
> the Apache License grants no rights to any third-party trademark.

## ESPHome API definitions (tests only)

`esphome/src/test/resources/api.proto` is aioesphomeapi's protocol definition
(Copyright 2018 Otto Winter, MIT License, see `api.proto.LICENSE` next to
it); the tests check WakePanel's message numbers against it. The app's own
code in `esphome/` is written from it and does not include it.

`esphome/src/test/resources/noise_nnpsk0_vector.json` is a test vector from
[cacophony](https://github.com/haskell-cryptography/cacophony) (public domain).

## Audio frontend

`app/src/main/kotlin/.../voice/wake/MicroFrontend.kt` is a Kotlin port of the
TensorFlow Lite Micro audio frontend
(`tensorflow/lite/experimental/microfrontend/lib`), Copyright 2018 The
TensorFlow Authors, Apache License 2.0
(<https://www.apache.org/licenses/LICENSE-2.0>).

The same file ports the fixed-point real FFT of KISS FFT:

```
Copyright (c) 2003-2010, Mark Borgerding

All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

    * Redistributions of source code must retain the above copyright notice,
      this list of conditions and the following disclaimer.
    * Redistributions in binary form must reproduce the above copyright
      notice, this list of conditions and the following disclaimer in the
      documentation and/or other materials provided with the distribution.
    * Neither the author nor the names of any contributors may be used to
      endorse or promote products derived from this software without specific
      prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.
```
