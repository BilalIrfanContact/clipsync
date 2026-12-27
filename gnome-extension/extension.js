import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import Meta from 'gi://Meta';
import St from 'gi://St';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';

const MAX_BYTES = 15 * 1024 * 1024;
const RECONNECT_DELAY_SEC = 2;

const IMAGE_MIMES = ['image/png', 'image/jpeg', 'image/webp'];
const TEXT_MIMES = ['text/plain;charset=utf-8', 'UTF8_STRING', 'text/plain'];

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder('utf-8');

/**
 * Compute canonical SHA-256 hex digest matching clipsyncd and the Android app.
 */
function computeClipHash(canonicalMime, rawBytes) {
    const checksum = new GLib.Checksum(GLib.ChecksumType.SHA256);
    checksum.update(textEncoder.encode(`${canonicalMime}:`));
    checksum.update(rawBytes);
    return checksum.get_string();
}

/**
 * Pick the preferred clipboard MIME type to sync (images first unless copying file URIs).
 */
function selectMime(mimetypes) {
    if (!mimetypes || mimetypes.length === 0)
        return null;

    const hasFileUris = mimetypes.includes('text/uri-list');
    if (!hasFileUris) {
        for (const mime of IMAGE_MIMES) {
            if (mimetypes.includes(mime))
                return {rawMime: mime, canonicalMime: mime, isImage: true};
        }
    }

    for (const mime of TEXT_MIMES) {
        if (mimetypes.includes(mime))
            return {rawMime: mime, canonicalMime: 'text/plain', isImage: false};
    }

    return null;
}

export default class ClipSyncExtension extends Extension {
    enable() {
        this._destroyed = false;
        this._cancellable = new Gio.Cancellable();
        this._conn = null;
        this._dataIn = null;
        this._outStream = null;
        this._writeQueue = [];
        this._writing = false;
        this._reconnectSourceId = 0;

        this._lastRemoteHash = null;
        this._lastSentHash = null;

        this._selection = global.display.get_selection();
        this._ownerChangedId = this._selection.connect(
            'owner-changed',
            (_sel, selectionType, _source) => {
                if (selectionType === Meta.SelectionType.SELECTION_CLIPBOARD)
                    this._onLocalClipboardChanged();
            }
        );

        this._connectToDaemon();
    }

    disable() {
        this._destroyed = true;

        if (this._ownerChangedId && this._selection) {
            this._selection.disconnect(this._ownerChangedId);
            this._ownerChangedId = 0;
        }
        this._selection = null;

        if (this._reconnectSourceId) {
            GLib.source_remove(this._reconnectSourceId);
            this._reconnectSourceId = 0;
        }

        if (this._cancellable) {
            this._cancellable.cancel();
            this._cancellable = null;
        }

        this._closeConnection();
        this._writeQueue = [];
        this._writing = false;
    }

    _socketPath() {
        const runtimeDir = GLib.get_user_runtime_dir();
        return GLib.build_filenamev([runtimeDir, 'clipsync.sock']);
    }

    _connectToDaemon() {
        if (this._destroyed)
            return;

        this._closeConnection();

        const path = this._socketPath();
        const address = Gio.UnixSocketAddress.new(path);
        const client = new Gio.SocketClient();

        client.connect_async(address, this._cancellable, (src, res) => {
            if (this._destroyed)
                return;

            try {
                const conn = src.connect_finish(res);
                this._conn = conn;
                this._outStream = conn.get_output_stream();
                this._dataIn = new Gio.DataInputStream({
                    base_stream: conn.get_input_stream(),
                    close_base_stream: true,
                });
                this._writeQueue = [];
                this._writing = false;

                this._enqueueMessage({
                    type: 'hello',
                    device: 'gnome-shell',
                    version: 1,
                });
                this._readNextLine();
            } catch (_err) {
                this._scheduleReconnect();
            }
        });
    }

    _scheduleReconnect() {
        if (this._destroyed || this._reconnectSourceId)
            return;

        this._reconnectSourceId = GLib.timeout_add_seconds(
            GLib.PRIORITY_DEFAULT,
            RECONNECT_DELAY_SEC,
            () => {
                this._reconnectSourceId = 0;
                this._connectToDaemon();
                return GLib.SOURCE_REMOVE;
            }
        );
    }

    _closeConnection() {
        try {
            this._conn?.close(null);
        } catch (_err) {
            // Ignore close errors during cleanup or reconnect.
        }
        this._conn = null;
        this._dataIn = null;
        this._outStream = null;
        this._writeQueue = [];
        this._writing = false;
    }

    _readNextLine() {
        if (this._destroyed || !this._dataIn)
            return;

        this._dataIn.read_line_async(
            GLib.PRIORITY_DEFAULT,
            this._cancellable,
            (stream, res) => {
                if (this._destroyed)
                    return;

                try {
                    const [line] = stream.read_line_finish_utf8(res);
                    if (line === null) {
                        this._closeConnection();
                        this._scheduleReconnect();
                        return;
                    }
                    this._handleDaemonMessage(line);
                    this._readNextLine();
                } catch (_err) {
                    this._closeConnection();
                    this._scheduleReconnect();
                }
            }
        );
    }

    _enqueueMessage(obj) {
        if (!this._outStream || this._destroyed)
            return;

        const bytes = GLib.Bytes.new(textEncoder.encode(`${JSON.stringify(obj)}\n`));
        this._writeQueue.push(bytes);
        this._drainWriteQueue();
    }

    _drainWriteQueue() {
        if (this._writing || !this._outStream || this._writeQueue.length === 0)
            return;

        this._writing = true;
        const nextBytes = this._writeQueue.shift();

        this._outStream.write_bytes_async(
            nextBytes,
            GLib.PRIORITY_DEFAULT,
            this._cancellable,
            (stream, res) => {
                this._writing = false;
                if (this._destroyed)
                    return;

                try {
                    const written = stream.write_bytes_finish(res);
                    const total = nextBytes.get_size();
                    if (written < total) {
                        const rest = GLib.Bytes.new_from_bytes(nextBytes, written, total - written);
                        this._writeQueue.unshift(rest);
                    }
                    this._drainWriteQueue();
                } catch (_err) {
                    this._closeConnection();
                    this._scheduleReconnect();
                }
            }
        );
    }

    _handleDaemonMessage(rawLine) {
        let msg;
        try {
            msg = JSON.parse(rawLine);
        } catch (_err) {
            return;
        }

        if (msg.type !== 'clip' || !msg.mime || !msg.data || !msg.hash)
            return;

        this._lastRemoteHash = msg.hash;
        this._lastSentHash = msg.hash;

        const clipboard = St.Clipboard.get_default();
        if (msg.mime === 'text/plain') {
            clipboard.set_text(St.ClipboardType.CLIPBOARD, msg.data);
        } else if (msg.mime.startsWith('image/')) {
            const decoded = GLib.base64_decode(msg.data);
            clipboard.set_content(
                St.ClipboardType.CLIPBOARD,
                msg.mime,
                GLib.Bytes.new(decoded)
            );
        }
    }

    _onLocalClipboardChanged() {
        if (this._destroyed || !this._selection || !this._outStream)
            return;

        let mimetypes;
        try {
            mimetypes = this._selection.get_mimetypes(Meta.SelectionType.SELECTION_CLIPBOARD);
        } catch (_err) {
            return;
        }

        const picked = selectMime(mimetypes);
        if (!picked)
            return;

        const memOut = Gio.MemoryOutputStream.new_resizable();
        this._selection.transfer_async(
            Meta.SelectionType.SELECTION_CLIPBOARD,
            picked.rawMime,
            -1,
            memOut,
            this._cancellable,
            (sel, res) => {
                if (this._destroyed)
                    return;

                try {
                    sel.transfer_finish(res);
                    memOut.close(null);
                    const glibBytes = memOut.steal_as_bytes();
                    const rawBytes = glibBytes.toArray();

                    if (!rawBytes || rawBytes.length === 0 || rawBytes.length > MAX_BYTES)
                        return;

                    const hash = computeClipHash(picked.canonicalMime, rawBytes);
                    if (hash === this._lastRemoteHash || hash === this._lastSentHash)
                        return;

                    this._lastSentHash = hash;
                    const data = picked.isImage
                        ? GLib.base64_encode(rawBytes)
                        : textDecoder.decode(rawBytes);

                    if (!data)
                        return;

                    this._enqueueMessage({
                        type: 'clip',
                        mime: picked.canonicalMime,
                        hash,
                        data,
                        ts: Date.now(),
                    });
                } catch (_err) {
                    // Clipboard owner changed mid-transfer; safe to ignore.
                }
            }
        );
    }
}
