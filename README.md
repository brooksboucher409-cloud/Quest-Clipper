# Quest Clipper

Status: source code. It has not been built into an app or tried on a headset.

## 1. Build the app file (needs a computer)
1. Unzip this folder.
2. Easiest: install Android Studio, choose Open, pick the QuestClipper folder,
   then Build > Build APK(s). The file is app/build/outputs/apk/debug/app-debug.apk.
3. Or: put the folder's contents (including the hidden .github folder) in a GitHub
   repository using GitHub Desktop. Open the Actions tab, wait for "Build APK",
   and download QuestClipper-apk.

## 2. Put it on the Quest
1. Turn on developer mode (Meta Horizon phone app, headset settings). Meta requires
   a developer account and an age minimum for this.
2. Plug the Quest into the computer and allow USB debugging in the headset.
3. Install app-debug.apk with SideQuest.
4. In the headset, open Library > Unknown Sources > Quest Clipper.

## 3. Use it
Start Replay, allow microphone and screen recording, then open your game.
Say your phrase or tap Save. Clips go to Movies/QuestClipper.

## Things to test
- A game using the microphone (voice chat) may stop voice commands from hearing you.
- Some games block sound capture.
- Open Clips may show a list inside the app instead of the Quest gallery.

If the build or app shows an error, paste it to Claude.
