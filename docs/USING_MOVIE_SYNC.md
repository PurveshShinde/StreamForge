# Using Movie Sync

**Movie Sync** lets you watch movies and TV series together in real time inside CloudStream with live chat, host moderation, and **Bring-Your-Own Firebase Realtime Database (RTDB)** synchronization protected by **AES-256-GCM end-to-end encryption**.

---

## 1. Create a Free Firebase Realtime Database

1. Open the [Firebase Console](https://console.firebase.google.com/) and click **Add project** (or select an existing project).
2. In the left sidebar, go to **Build → Realtime Database** and click **Create Database**.
3. Choose any database location and start in **Test mode** (you will replace the rules in the next step).
4. Copy your **Database URL** from the top of the Realtime Database **Data** tab:
   - Example: `https://your-project-default-rtdb.firebaseio.com`
   - Or regional URL: `https://your-project-default-rtdb.asia-southeast1.firebasedatabase.app`

---

## 2. Configure Firebase Security Rules

In the Firebase Console, open **Realtime Database → Rules**, replace the default rules with the following, and click **Publish**:

```json
{
  "rules": {
    ".read": false,
    ".write": false,
    "rooms": {
      ".read": false,
      ".write": false,
      "$roomId": {
        ".read": "$roomId.matches(/^[A-Z0-9]{6}$/)",
        ".write": "$roomId.matches(/^[A-Z0-9]{6}$/)",
        "meta": {
          ".validate": "newData.hasChildren(['hostId', 'locked', 'createdAt', 'expiresAt']) && newData.child('locked').isBoolean()"
        },
        "permissions": {
          ".validate": "newData.hasChildren(['allowGuestPlayPause', 'allowGuestSeek', 'allowGuestEpisodeChange'])"
        },
        "playback": {
          ".validate": "newData.hasChildren(['payload', 'actionBy', 'sequence']) && newData.child('payload').isString() && newData.child('payload').val().length <= 4096"
        },
        "participants": {
          "$uid": {
            ".validate": "newData.hasChildren(['payload', 'isHost', 'joinedAt', 'lastSeen']) && newData.child('payload').isString() && newData.child('payload').val().length <= 512"
          }
        },
        "chat": {
          "$msgId": {
            ".validate": "newData.hasChildren(['senderId', 'payload', 'timestamp']) && newData.child('payload').isString() && newData.child('payload').val().length <= 2048"
          }
        }
      }
    }
  }
}
```

### Why These Rules Work With Movie Sync
- **No room enumeration**: Root `/` and `/rooms` have `.read: false`, so nobody can list active rooms (`GET /rooms.json` is blocked). Only someone with the exact 6-character room code can access `/rooms/<ROOM_ID>`.
- **Schema & size validation**: Every write to `meta`, `permissions`, `playback`, `participants`, and `chat` is validated against the exact fields and payload size limits used by **MovieSync**.
- **Delete support**: Leaving a room (`DELETE /participants/<uid>`) and ending/cleaning up an empty room (`DELETE /rooms/<roomId>`) are allowed under `$roomId` `.write`.

---

## 3. Install MovieSync in CloudStream

1. Open **CloudStream** → **Settings** → **Extensions** → **Add repository**.
2. Enter:
   ```text
   https://raw.githubusercontent.com/PurveshShinde/StreamForge/builds/repo.json
   ```
3. Open **Stream Forge** and install **MovieSync**.

---

## 4. Set Up & Start a Party

1. Start playing any movie or episode in CloudStream.
2. Tap the circular **Movie Sync** button (bottom-right of the player).
3. **Server**: Tap **Server** to expand it, paste your Firebase Realtime Database URL (e.g. `https://your-project.firebaseio.com`), and tap **Save**.
4. **You**: Enter your preferred **Display name** and tap **Save**.
5. **Create new room**:
   - Tap **Create new room** under **Start a party**.
   - Tap the **Copy** icon next to the 6-character room code to copy the invite link:
     ```text
     https://your-project.firebaseio.com#ABC123
     ```
   - Send this invite link (or just the 6-character room code `ABC123`) to your friends.

---

## 5. Join a Room

On a friend's device (with **MovieSync** installed and the **same video** open):
1. Tap the **Movie Sync** button (bottom-right of the player).
2. Optionally set their **Display name** under **You**.
3. Under **Start a party → or join one**:
   - Paste the full invite link (`https://your-project.firebaseio.com#ABC123`), **or**
   - If their **Server** URL is already saved, paste `ABC123`.
4. Tap **Join**.

---

## 6. Controls, Moderation & Chat

- **Chat**: Tap the circular **Chat** icon (bottom-left of the player, above the timestamp) to open/close the live chat drawer. An unread badge shows new messages.
- **Lock Room (`🔒` / `🔓`)** *(Host only)*: Blocks new users from joining the room while keeping current participants connected.
- **Permissions** *(Host only)*: Tap any guest in the participant list to toggle whether guests can **Play/Pause**, **Seek**, or **Change episode**.
- **Kick / Promote** *(Host only)*: Tap `✕` next to a guest to remove them, or long-press a guest's row to promote them to Host.
- **Resync now**: Forces immediate playback sync across the room.
- **Leave room**: Removes only you from the room. If you were the last person in the room, the room is automatically deleted from Firebase.
- **End room** *(Host only)*: Deletes the entire room immediately and closes the session for all connected guests.
- **Advanced**: Customize icon visibility, drag/reposition icons via touchpad, change chat panel width/theme, and adjust sync polling interval.

---

## 7. Privacy & Encryption Details

- **Database Encryption (AES-256-GCM)**: All room activity inside Firebase (`playback` state, `participants` display names, and `chat` messages) is AES-256-GCM encrypted in `payload` blobs using a key derived from the room code, so invite links stay clean (`https://your-project.firebaseio.com#ABC123`) while Firebase Console data remains encrypted.
- **Resilient Connections**: Brief network drops or app backgrounding do **not** delete your room; the SSE stream automatically reconnects with exponential backoff (`1s` to `15s`).
- **Room Expiration**: Rooms have a 24-hour TTL (`expiresAt`) and are deleted immediately when the last participant taps **Leave room** or when the host taps **End room**.
