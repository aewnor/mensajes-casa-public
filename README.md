# Mensajes casa

[![Download APK](https://img.shields.io/github/v/release/aewnor/mensajes-casa-public?label=Download%20APK&style=for-the-badge&logo=android&logoColor=white&color=3ddc84)](https://github.com/aewnor/mensajes-casa-public/releases/latest) [![Donate with PayPal](https://img.shields.io/badge/Donate-PayPal-0070ba?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.me/sergigavilan)

Fork of [Fossify Messages](https://github.com/FossifyOrg/Messages) (GPL-3.0) that turns your phone's SMS inbox into a
bridge between **home automation / chat apps** and a **car**. The car (a Tesla, any Bluetooth MAP-capable head unit)
reads the phone's SMS over Bluetooth, announces them and lets you dictate a reply; this app puts the right messages in that
inbox and sends the answers where they belong.

> Basado en Fossify Messages. All the original SMS/MMS features remain; the additions live in **Settings › Casa**.

## What it does

| Feature | How |
|---|---|
| **Notifications as SMS** | A notification listener turns notifications of the apps you choose (WhatsApp, Telegram, Signal… or any app) into SMS from a fictional number per conversation (`+34900000100…899`). Every app has one number of its own, shared by all its conversations. |
| **Replies from the car** | What the car writes to a chat number is sent back through the notification's own *Reply* action. |
| **Home Assistant as a Mobile App** | The app registers in Home Assistant like the official Companion app: `notify.mobile_app_<device>` delivers notices to the car, replies/commands come back as events and sensors. Works through Nabu Casa, no broker, no open ports. |
| **Command contacts** | A contact such as `home1` (`+34900000001`) is created in the phone book; whatever the car writes to it reaches Home Assistant as a command with its id. |
| **Only when driving** | Choose the Bluetooth devices of your car (by MAC): nothing is forwarded unless one of them is connected. |
| **Mute per trip** | When the car connects, a notification with a *Mute* button stops forwarding until the next connection (replies to what you just wrote still arrive). It can be turned off in settings. |
| **Apps without chats** | Apps that post plain notifications (an assistant, a delivery app…) get one number too. A dictated reply goes through the notification's *Reply* button, or straight to the app if it implements the direct-reply broadcast (below). |
| **Two tabs** | The conversation list is split into **Real SMS** and **Home** (everything the app generates); swipe or tap to switch. Each tab shows its unread count and *⋮ › Mark tab as read* clears it at once. |
| **App icons** | Conversations of an app show its icon; contacts of app numbers and command contacts get the app icon as their photo (only if they have none). Inside an app's conversation, its icon in the toolbar opens the app. |
| **Simple input** | A key-protected broadcast (`es.sergi.mensajescasa.MENSAJE`), usable from the Companion's `command_broadcast_intent`, also leaves a notice in the inbox. |

Every message of an app comes from one number (the app's own), so add it to your contacts from **Settings › Casa › Apps › + Contacts**: the car will say "message from WhatsApp". A reply dictated to that number goes to the last conversation that wrote.

Privacy: the contents of the forwarded notifications are stored in the SMS inbox; the app has no analytics and talks only to
your own Home Assistant. Secrets (HA token, webhook, secret) are encrypted with the Android Keystore.

## Setup

1. Download the APK from the [latest release](https://github.com/aewnor/mensajes-casa-public/releases/latest), install it and make it the **default SMS app** (Settings › Apps › Default apps). On sideloaded installs Android may
   require *Allow restricted settings* in the app info first.
2. **Settings › Casa**: grant *Notification access*, switch on *Forward notifications as SMS*, then pick apps
   (**Apps**) and conversations.
3. Pair the phone with the car, enable *Sync messages* in the car's Bluetooth profile for the phone, and choose the car in
   *Car Bluetooth devices*.

## Home Assistant

1. Create a **non-admin** HA user for the app and a long-lived access token for it.
2. In the app: *Home Assistant (Mobile App)* → URL, token, device name → **Register**. The first time HA may need a restart
   before `notify.mobile_app_<device>` appears.
3. Send a notice to the car:

```yaml
action: notify.mobile_app_mensajes_casa
data:
  message: "The garage door is open"
  title: Casa            # sender shown in the car (default "Casa")
  data:
    aviso: 1             # only if the phone is in the car
    id: garaje           # optional: the next thing dictated is sent back with this id
    ts: "{{ now().timestamp() | int }}"   # notices older than 10 minutes are dropped
```

4. Receive what is dictated in the car:

```yaml
triggers:
  - trigger: event
    event_type: mensajes_casa_respuesta   # {id, de, texto, ts}
  - trigger: event
    event_type: mensajes_casa_comando     # {id, contacto, de, texto, ts}
```

Entities created for the device: `sensor` *Última respuesta*, *Último comando*, *Pregunta pendiente*; `binary_sensor`
*En el coche*, *Conexión push*. Notices sent while the push connection is down are lost (Home Assistant does not queue them):
check *Conexión push* before sending something important.

### Simple input (broadcast)

With the Companion app on the same phone, without registering anything:

```yaml
action: notify.mobile_app_your_phone
data:
  message: command_broadcast_intent
  data:
    intent_action: es.sergi.mensajescasa.MENSAJE
    intent_package_name: es.sergi.mensajescasa
    intent_extras: "clave:YOUR_KEY,aviso:1,texto_url:{{ 'Hello, world' | urlencode }}"
```

The key is shown in *Settings › Casa*. Replies to a question (`id:`) need the device registered in Home Assistant.

### Direct reply for your own app

An app that wants what the car dictates to its number even when it has posted no notification can declare a receiver for
the action `<its.package>.COCHE_SMS`. Mensajes casa sends it as an ordered broadcast restricted to that package, with the
text in the `texto` extra and its identity shared (Android 14+), so the receiver can check
`getSentFromPackage() == "es.sergi.mensajescasa"`. Set the result code to `1` to accept it; anything else falls back to the
*Reply* button of the app's last notification. Answer with a notification and it comes back to the car as an SMS.

## Building

`./gradlew :app:assembleFossRelease`. The CI workflow (`.github/workflows/casa.yml`) builds and signs the APK with the keystore
stored in the repository secrets `SIGNING_KEYSTORE_BASE64`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD` and
`SIGNING_STORE_PASSWORD`; without them it uses a throw-away key (such a build cannot update one signed with another key).

## License

GPL-3.0, like Fossify Messages. See `LICENSE`. If it is useful to you, you can support the project:

[![Donate with PayPal](https://img.shields.io/badge/Donate-PayPal-0070ba?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.me/sergigavilan)
