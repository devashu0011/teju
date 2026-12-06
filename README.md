# Teju — "Hey Teju, do this"

A personal Android voice assistant. Say **"Hey Teju"**, wait for the beep, then say what you want.
It can play songs on YouTube, pause and resume them, scroll and share reels, take photos and videos and send them on WhatsApp or Instagram, send SMS, make calls, and tap, type and scroll in any app.

Android 11 or newer. This is for your own phone; it isn't meant for the Play Store.

---

## Part 1 — Get the APK (no Android Studio needed)

GitHub builds the APK for you, for free.

1. **Make a GitHub account** at https://github.com if you don't have one.
2. **Create a new repository**: click **+** (top right) → **New repository** → name it `Teju` → choose **Private** → click **Create repository**. Don't add a README.
3. **Upload the code** using one of these:
   - **Easy way (browser):** on the empty repo page click **"uploading an existing file"**. Unzip `Teju.zip` on your computer, open the `Teju` folder, select **everything inside it** (including the hidden `.github` folder; on a Mac press `Cmd+Shift+.` to show hidden files), and drag it all into the page. Click **Commit changes**.
     *If `.github` won't upload by drag and drop:* click **Add file → Create new file**, type the name `.github/workflows/build.yml`, paste in the contents of that file, and commit.
   - **With git (terminal):** in the unzipped `Teju` folder run:
     ```bash
     git remote add origin https://github.com/YOUR-USERNAME/Teju.git
     git branch -M main
     git push -u origin main
     ```
4. **Wait for the build:** open the **Actions** tab in your repo. A run called **"Build Teju APK"** starts on its own and takes about 5–8 minutes. A green tick means it worked.
5. **Download the APK:** on your phone, open your repo → **Releases** (right side, or `github.com/YOUR-USERNAME/Teju/releases`) → newest **Teju build N** → tap **Teju.apk**.
   (The APK is also attached to every Actions run under **Artifacts**, as a zip.)

Every time you change the code and push, a new APK is built. Because the project has a fixed signing key (`app/teju-debug.keystore`), new versions install **over** the old one, and your permissions stay on.

> Keep the repo **private**. The signing key is a throwaway debug key, but anyone with it could sign an app that installs as an update to yours.

### Optional: build on your own computer
Install Android Studio, open the `Teju` folder, wait for it to sync, then choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**. You can also run `./gradlew assembleDebug` in a terminal. The APK appears at `app/build/outputs/apk/debug/app-debug.apk`.

---

## Part 2 — Install and set up on your phone (once)

1. Open the downloaded **Teju.apk**. If Android asks, allow **"Install unknown apps"** for your browser or Files app, then tap **Install**.
   If Play Protect warns you, tap **More details → Install anyway** (it's your own app).
2. Open **Teju** and go down the screen:
   1. **Allow mic, camera, contacts, SMS, calls, photos** → allow everything.
   2. **Display over other apps** → switch on for Teju.
   3. **Phone control (Accessibility)**. On Android 13 and newer this is blocked for apps installed from an APK, so first tap **App info** → **⋮** (top right) → **Allow restricted settings**. Then tap **Turn on phone control** → **Installed apps / Downloaded apps** → **Teju** → **On**.
   4. **Battery** → **Allow**, so Teju keeps listening in the background.
      On Xiaomi, Oppo, Vivo, Realme, OnePlus or Samsung, also open **Settings → Apps → Teju → Battery** and choose **Unrestricted / No restrictions**. On Xiaomi, switch on **Autostart** too.
   5. **Download voice model** (36 MB, once). This is the offline listener for "Hey Teju".
   6. Tap **Save & start Teju**. A purple bubble appears and Teju says "Teju is ready".
3. **Test the wake word:** say "Hey Teju" and watch the **Live test** line. You should hear a beep and the bubble turns green.
   If it doesn't wake, look at what **Heard:** shows (e.g. "hey to you"), tap **Add last heard as a wake phrase**, then stop and start Teju again.

### The bubble
| Colour | Meaning |
|---|---|
| Purple | Waiting for "Hey Teju" |
| Green | Listening to your command |
| Red | Recording video (tap to stop) |
| Grey | Tap-to-talk only (wake word off or model not downloaded) |

- **Tap** the bubble to talk without saying "Hey Teju".
- **Long-press** the bubble to switch "Hey Teju" off or on (to save battery).
- **Drag** the bubble to move it.
- To stop Teju completely, use **Stop** in its notification.

---

## Things you can say

Say **"Hey Teju"**, wait for the beep, then:

**Music & videos**
- play Kesariya · play lo-fi beats on YouTube · play Believer on Spotify · play Tum Hi Ho on YouTube Music
- pause · play / play it back / resume · next · previous · fast forward · rewind
- volume up · volume down · set volume to 50 · mute · unmute

**Reels & Shorts**
- open reels · open shorts
- next reel · previous reel · scroll down · swipe up
- keep scrolling · keep scrolling every 10 seconds · stop
- like this
- pause · play (taps the reel)
- send this reel to Rahul *(Instagram DM)* · send this reel to Rahul on WhatsApp
- share this video with Mom *(YouTube → WhatsApp)*

**Camera**
- take a photo · take a selfie · click a picture with the front camera
- take a photo and send it to Mom on WhatsApp
- take a selfie and send it to Priya on Instagram
- record a video · record a 30 second video · record a selfie video
- record a 10 second video and send it to Dad on WhatsApp
- stop recording *(or tap the red bubble)*
- send the last photo to Dad · send the video to Mom on Instagram · send it to Rahul

Photos are saved in **Pictures/Teju** and videos in **Movies/Teju**.

**Messages & calls**
- WhatsApp Mom saying I'll be late · send a message to Dad on WhatsApp saying call me
- Instagram message Rahul saying see you tonight
- text Dad saying I reached · send an SMS to 98xxxxxxxx saying hi
- call Mom · video call Priya · call Rahul on WhatsApp
- open chat with Mom
- send an email to Rahul about the trip saying see you Monday

By default Teju reads the message back and asks **"Send it?"**. Answer **yes** or **no**. You can switch this off in the app.

**Phone control**
- open Instagram / WhatsApp / Camera / Settings (any app)
- tap Follow · tap on the screen · type hello · scroll down · go back · go home
- take a screenshot · lock the phone · show notifications · recent apps
- turn on flashlight · turn off flashlight · open wifi · bluetooth settings
- read the screen

**Everyday**
- set an alarm for 6:30 am · wake me up at 7 · remind me to drink water at 4 pm
- set a timer for 5 minutes
- take a note buy milk · read my notes
- what time is it · what's the date · battery
- search for weather today · shop for running shoes · go to wikipedia.org
- find file resume *(needs "all files access")*

---

## How it works

| File | What it does |
|---|---|
| `AssistantService.kt` | Background service: the wake word → listen → act → speak loop, plus the floating bubble |
| `WakeWordEngine.kt` | Offline "Hey Teju" listener (Vosk, runs on the phone) |
| `CommandHandler.kt` | Turns what you said into actions (all the phrases above) |
| `Automation.kt` | Step-by-step automation of WhatsApp, Instagram and YouTube screens; contact lookup |
| `PhoneControlService.kt` | Accessibility service: reads the screen, taps, swipes, types |
| `CameraHelper.kt` | Takes photos and videos with a small floating preview |
| `MainActivity.kt` | Setup screen |

- The **wake word** is detected entirely offline. Your **command** is turned into text by Google's speech recognition, which is more accurate for names and song titles.
- **WhatsApp and Instagram sending** works by tapping through their screens for you, the way you would. If those apps change their layout, a step can fail. Teju then leaves the screen open and tells you to finish it with one tap.
- To add a new command, add one line to the `rules` list in `CommandHandler.kt` (a regex plus an action), push, and GitHub builds a new APK.

## Troubleshooting
- **"Hey Teju" doesn't wake it:** use the Live test and add what it hears as a wake phrase. Speak clearly, wait for the beep, then speak your command.
- **Teju stops after a while:** set battery to Unrestricted (see step 4 above) and keep the notification.
- **"Please turn on Teju in Accessibility settings":** do step 3. After installing a new version you may need to turn it off and on again.
- **Send fails on WhatsApp:** check the country code in the app (India = 91), and that the contact is saved with a mobile number.
- **Accessibility is greyed out:** you skipped **Allow restricted settings** (step 3).
- **The build failed on GitHub:** open the failed run in **Actions** and read the red step. The usual cause is the `.github/workflows/build.yml` file missing because the `.github` folder wasn't uploaded.
