#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Plays Home Assistant's part against WakePanel's ESPHome API, with aioesphomeapi.

Steps, as Home Assistant's ESPHome integration does them:

1. plaintext: device info (a new device offers encryption and provisioning)
2. provisioning: the key over a Noise connection with the all-zero key
3. plaintext again: refused ("requires encryption")
4. with the key: device info, wake word configuration, voice assistant.
   The voice part waits for the device to start a conversation (a wake word
   on the panel, the microphone button, or the test device's own), answers it
   with events and a short spoken answer, then sends an announcement.
   With --announce URL it then plays that media as an announcement.
5. with --forget: removes the key again (what removing the device in Home
   Assistant does)

    pip install aioesphomeapi==46.30.0   # the version Home Assistant pins
    python3 tools/esphome-check/check.py 127.0.0.1 [--port 6053] [--key KEY] [--forget]

Without --key it provisions a new random key and prints it. With --key it
skips steps 1-3 (a device that is already provisioned).
"""

import argparse
import asyncio
import base64
import math
import secrets
import struct
import sys
import time

from aioesphomeapi import (
    APIClient,
    RequiresEncryptionAPIError,
    VoiceAssistantEventType,
    ZERO_NOISE_PSK,
)


def ok(msg: str) -> None:
    print(f"OK   {msg}")


def fail(msg: str) -> None:
    print(f"FAIL {msg}")
    sys.exit(1)


def tone(seconds: float, rate: int = 16000) -> bytes:
    n = int(seconds * rate)
    return b"".join(struct.pack("<h", int(8000 * math.sin(2 * math.pi * 440 * i / rate))) for i in range(n))


async def capabilities(cli: APIClient, info) -> None:
    """What Home Assistant asks on every connect (API 1.15+: a request of its own)."""
    caps = await cli.device_capabilities_compat(info)
    flags = caps.voice_assistant.feature_flags
    if flags != info.voice_assistant_feature_flags:
        fail(f"capabilities report voice flags {flags}, device info {info.voice_assistant_feature_flags}")
    ok(f"capabilities (API {cli.api_version.major}.{cli.api_version.minor}): voice flags {flags}")


async def provision(host: str, port: int) -> str:
    cli = APIClient(host, port, "", noise_psk=None, client_info="esphome-check")
    await cli.connect(login=True)
    info = await cli.device_info()
    await capabilities(cli, info)
    await cli.disconnect()
    ok(f"plaintext device info: {info.name} ({info.friendly_name}), mac {info.mac_address}, "
       f"voice flags {info.voice_assistant_feature_flags}")
    if not (info.api_encryption_supported and info.api_encryption_provisionable):
        fail("a new device must offer encryption and provisioning")
    ok("encryption supported and provisionable")

    key = base64.b64encode(secrets.token_bytes(32)).decode()
    cli = APIClient(host, port, "", noise_psk=ZERO_NOISE_PSK, client_info="esphome-check")
    await cli.connect(login=True)
    if not await cli.noise_encryption_set_key(key.encode()):
        fail("the device refused the key")
    await cli.disconnect()
    ok(f"key set over the provisioning key: {key}")

    await asyncio.sleep(0.3)
    cli = APIClient(host, port, "", noise_psk=None, client_info="esphome-check")
    try:
        await cli.connect(login=True)
        fail("plaintext still accepted after the key was set")
    except RequiresEncryptionAPIError:
        ok("plaintext now refused: requires encryption")
    finally:
        await cli.disconnect(force=True)
    return key


async def voice(host: str, port: int, key: str, wait: float, forget: bool, announce_url: str | None,
                only_announce: bool = False, wake_words: str | None = None) -> None:
    cli = APIClient(host, port, "", noise_psk=key, client_info="esphome-check")
    await cli.connect(login=True)
    info = await cli.device_info()
    await capabilities(cli, info)
    ok(f"encrypted device info: {info.name}, version {info.project_version} (ESPHome {info.esphome_version}), "
       f"provisionable={info.api_encryption_provisionable}")
    entities, services = await cli.list_entities_services()
    ok(f"entities: {len(entities)}, services: {len(services)}")

    config = await cli.get_voice_assistant_configuration(5)
    ok("wake words: " + ", ".join(f"{w.id}={w.wake_word}" for w in config.available_wake_words)
       + f"; active {list(config.active_wake_words)}, max {config.max_active_wake_words}")
    wanted = wake_words.split(",") if wake_words is not None else list(config.active_wake_words)
    await cli.set_voice_assistant_configuration([w for w in wanted if w])
    config = await cli.get_voice_assistant_configuration(5)
    ok(f"active wake words now {list(config.active_wake_words)}")

    started = asyncio.Event()
    stopped = asyncio.Event()
    announced = asyncio.Event()
    audio = bytearray()
    start_info: dict = {}

    async def handle_start(conversation_id, flags, audio_settings, wake_word_phrase, wake_word_audio=None):
        start_info.update(phrase=wake_word_phrase, wake=wake_word_audio, t=time.monotonic())
        started.set()
        return 0

    async def handle_stop(abort: bool) -> None:
        start_info["abort"] = abort
        stopped.set()

    async def handle_audio(data: bytes, data2: bytes | None = None) -> None:
        audio.extend(data)

    async def handle_announcement_finished(finished) -> None:
        announced.set()

    if only_announce:
        cli.subscribe_voice_assistant(
            handle_start=handle_start,
            handle_stop=handle_stop,
            handle_audio=handle_audio,
            handle_announcement_finished=handle_announcement_finished,
        )
        for url in announce_url.split(","):
            t0 = time.monotonic()
            try:
                await cli.send_voice_assistant_announcement_await_response(url, 60, "Ansage")
            except TimeoutError:
                fail(f"announcement {url} not finished")
            ok(f"announcement {url} finished after {time.monotonic() - t0:.1f} s")
        await cli.disconnect()
        return

    unsub = cli.subscribe_voice_assistant(
        handle_start=handle_start,
        handle_stop=handle_stop,
        handle_audio=handle_audio,
        handle_announcement_finished=handle_announcement_finished,
        wake_word_audio=True,
    )
    print(f"...  waiting up to {wait:.0f} s for the device to start a conversation "
          "(say the wake word or tap the microphone button)")
    try:
        await asyncio.wait_for(started.wait(), wait)
    except TimeoutError:
        fail("no conversation started")
    wake = start_info["wake"]
    ok(f"conversation started: phrase={start_info['phrase']!r}, "
       + (f"wake word {wake.wake_word_id} p={wake.probability:.2f}/{wake.probability_cutoff:.2f}, "
          f"{wake.audio_bytes} bytes before it" if wake else "no wake word (button)"))

    send = cli.send_voice_assistant_event
    send(VoiceAssistantEventType.VOICE_ASSISTANT_RUN_START, {})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_STT_START, {})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_STT_VAD_START, {})
    await asyncio.sleep(1.0)
    send(VoiceAssistantEventType.VOICE_ASSISTANT_STT_VAD_END, {})
    try:
        await asyncio.wait_for(stopped.wait(), 20)
    except TimeoutError:
        fail("the device did not end its audio")
    ok(f"audio received: {len(audio)} bytes ({len(audio) / 32000:.1f} s), ended (abort={start_info['abort']})")
    if wake and wake.audio_bytes and len(audio) < wake.audio_bytes:
        fail("less audio than the wake word audio announced")

    send(VoiceAssistantEventType.VOICE_ASSISTANT_STT_END, {"text": "Wie spät ist es?"})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_INTENT_START, {})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_INTENT_END,
         {"conversation_id": "check", "continue_conversation": "0", "speech": "Es ist zwölf Uhr."})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_TTS_START, {"text": "Es ist zwölf Uhr."})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_TTS_END, {"url": "http://example.invalid/answer.wav"})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_TTS_STREAM_START, {})
    answer = tone(1.0)
    for i in range(0, len(answer), 1024):
        cli.send_voice_assistant_audio(answer[i:i + 1024])
        await asyncio.sleep(1024 / 32000 * 0.9)
    send(VoiceAssistantEventType.VOICE_ASSISTANT_TTS_STREAM_END, {})
    send(VoiceAssistantEventType.VOICE_ASSISTANT_RUN_END, {})
    t0 = time.monotonic()
    try:
        await asyncio.wait_for(announced.wait(), 10)
    except TimeoutError:
        fail("no 'finished' after the spoken answer")
    ok(f"answer played, finished after {time.monotonic() - t0:.1f} s")

    if announce_url:
        t0 = time.monotonic()
        try:
            await cli.send_voice_assistant_announcement_await_response(
                announce_url, 60, "Das Essen ist fertig.")
        except TimeoutError:
            fail("announcement not finished")
        ok(f"announcement {announce_url} finished after {time.monotonic() - t0:.1f} s")

    unsub()
    await cli.disconnect()

    if forget:
        cli = APIClient(host, port, "", noise_psk=key, client_info="esphome-check")
        await cli.connect(login=True)
        if not await cli.noise_encryption_set_key(b""):
            fail("the device kept its key")
        await cli.disconnect()
        ok("key removed; the device is new again")


async def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("host")
    p.add_argument("--port", type=int, default=6053)
    p.add_argument("--key", help="the device's key, if it already has one")
    p.add_argument("--wait", type=float, default=60, help="seconds to wait for a conversation")
    p.add_argument("--forget", action="store_true", help="remove the key at the end")
    p.add_argument("--announce", metavar="URL", help="then announce this media URL (mp3, wav, ...)")
    p.add_argument("--wake-words", help="set the active wake words (comma-separated ids)")
    p.add_argument("--only-announce", action="store_true",
                   help="skip the conversation; announce the --announce URLs (comma-separated)")
    a = p.parse_args()
    key = a.key or await provision(a.host, a.port)
    await voice(a.host, a.port, key, a.wait, a.forget, a.announce, a.only_announce, a.wake_words)


if __name__ == "__main__":
    asyncio.run(main())
