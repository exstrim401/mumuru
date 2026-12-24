# <img src="./docs/mumuru.png" alt="" width="36" height="36" align="absmiddle"> Mumuru

An Android RSS podcast/ASMR listening app.

[<img src="./docs/badge_obtainium.png" alt="Get it on Obtainium" width="200">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/exstrim401/mumuru)

## Features

- search posts by tags
- offline downloads
- bit-perfect USB DAC support
- integer FLAC decoding at 16, 24 and 32 bits with [libFLAC](https://xiph.org/flac/)
- optional lossless WAV-to-FLAC conversion for integer PCM downloads
- folders for tags with ability to hide them from the default feed

Sadly, not all Patreon creators support RSS feeds, so this app supports signing in to your Patreon account. Warning! That probably violates the TOS.

## Building

Install Android SDK Platform 37, NDK 27.3.13750724 and CMake 3.22.1, then run `./gradlew assembleDebug`.
