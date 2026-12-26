# Yaoigram

A fork of [Nagram XF](https://github.com/Keeperorowner/NagramXF) with additional features.
Includes most features from exteraGram and AyuGram.


## Features

Apart from [Nagram XF](https://github.com/Keeperorowner/NagramXF) features, Yaoigram adds:

- **YouTube Music** - Full in-app support (search, library, playlists, radio, audio/video streaming, chat sharing, and deep links)
- **Player Lyrics** - Lyrics powered by [LRCLIB](https://lrclib.net), with live lyrics in the mini player bar
- **AI Integration** - Ask AI about any chat or message, plus AI Auto-Reply with custom prompts and AI stickers/GIFs


## Download

* [Telegram Channel](https://t.me/Yaoigram_dev)
* [CI Channel](https://t.me/Yaoigram_CI)
* [GitHub Releases](https://github.com/wtflol123/Yaoigram/releases)

## Compilation Guide

1. Clone the repository with its submodules:

    ```bash
    git clone --recursive --shallow-submodules https://github.com/wtflol123/Yaoigram.git Yaoigram
    ```

    If you already cloned the repository without submodules, run:

    ```bash
    git submodule update --init --recursive --depth=1
    ```

2. Obtain API credentials (`TELEGRAM_APP_ID` and `TELEGRAM_APP_HASH`) from [Telegram Developer Portal](https://my.telegram.org/auth). Create `local.properties` in the project root with:

   ```properties
   TELEGRAM_APP_ID=<your_telegram_app_id>
   TELEGRAM_APP_HASH=<your_telegram_app_hash>
   ```

3. For APK signing: Replace `release.keystore` with your keystore and add signing configuration to `local.properties`:

   ```properties
   KEYSTORE_PASS=<your_keystore_password>
   ALIAS_NAME=<your_alias_name>
   ALIAS_PASS=<your_alias_password>
   ```

4. For FCM support: Replace `TMessagesProj/google-services.json` with your own configuration file.

5. Replace project-specific metadata:

    - Set your Google Maps API key in the `com.google.android.maps.v2.API_KEY` meta-data entry in `TMessagesProj/src/main/AndroidManifest.xml`.
    - Set `BaseRemoteHelper.CHANNEL_METADATA_ID` in `TMessagesProj/src/main/java/tw/nekomimi/nekogram/helpers/remote/BaseRemoteHelper.java` to your metadata channel's numeric ID, without the `-100` prefix.

6. Open the project in Android Studio to start building.

## Notice

This project reverse-engineered and uses some code from closed-source projects.

For the functionality obtained through reverse engineering in this section, I listed the original developers as the contributors.

## Acknowledgments

- [NagramXF](https://github.com/Keeperorowner/NagramXF)
- [AyuGram](https://github.com/AyuGram/AyuGram4A)
- [Cherrygram](https://github.com/arsLan4k1390/Cherrygram)
- [exteraGram](https://github.com/exteraSquad/exteraGram)
- [OctoGram](https://github.com/OctoGramApp/OctoGram)
- [LRCLIB](https://lrclib.net)
