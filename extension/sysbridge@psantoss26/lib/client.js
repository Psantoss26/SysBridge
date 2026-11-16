// Cliente del socket de agentes de sysbridged: JSON por líneas, reconexión automática.
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';

export const RUNTIME_DIR = GLib.getenv('SYSBRIDGE_RUNTIME_DIR') || '/run/sysbridge';
const RECONNECT_SECONDS = 5;

export class SysBridgeClient {
    constructor({onMessage, onConnected, onDisconnected}) {
        this._onMessage = onMessage;
        this._onConnected = onConnected;
        this._onDisconnected = onDisconnected;
        this._path = GLib.build_filenamev([RUNTIME_DIR, 'agent.sock']);
        this._queue = [];
        this._writing = false;
        this._conn = null;
        this._cancellable = null;
        this._retryId = 0;
        this._stopped = true;
        this._encoder = new TextEncoder();
    }

    get connected() {
        return this._conn !== null;
    }

    start() {
        this._stopped = false;
        this._connect();
    }

    stop() {
        this._stopped = true;
        if (this._retryId) {
            GLib.source_remove(this._retryId);
            this._retryId = 0;
        }
        this._teardown(false);
    }

    send(msg) {
        if (!this._conn)
            return false;
        this._queue.push(this._encoder.encode(`${JSON.stringify(msg)}\n`));
        this._flush();
        return true;
    }

    _connect() {
        this._cancellable = new Gio.Cancellable();
        const cancellable = this._cancellable;
        const client = new Gio.SocketClient();
        client.connect_async(Gio.UnixSocketAddress.new(this._path), cancellable, (c, res) => {
            let conn;
            try {
                conn = c.connect_finish(res);
            } catch (e) {
                if (!cancellable.is_cancelled())
                    this._scheduleRetry();
                return;
            }
            if (cancellable.is_cancelled()) {
                conn.close(null);
                return;
            }
            this._conn = conn;
            this._input = new Gio.DataInputStream({
                base_stream: conn.get_input_stream(),
                close_base_stream: false,
            });
            this.send({type: 'hello', role: 'extension'});
            this._onConnected?.();
            this._readLoop(cancellable);
        });
    }

    _readLoop(cancellable) {
        this._input.read_line_async(GLib.PRIORITY_DEFAULT, cancellable, (stream, res) => {
            let line;
            try {
                [line] = stream.read_line_finish_utf8(res);
            } catch (e) {
                if (!cancellable.is_cancelled())
                    this._teardown(true);
                return;
            }
            if (line === null) {
                this._teardown(true);
                return;
            }
            try {
                this._onMessage?.(JSON.parse(line));
            } catch (e) {
                logError(e, 'SysBridge: mensaje no válido');
            }
            if (!cancellable.is_cancelled())
                this._readLoop(cancellable);
        });
    }

    _flush() {
        if (this._writing || !this._conn || this._queue.length === 0)
            return;
        this._writing = true;
        const data = this._queue.shift();
        const out = this._conn.get_output_stream();
        out.write_all_async(data, GLib.PRIORITY_DEFAULT, this._cancellable, (s, res) => {
            this._writing = false;
            try {
                s.write_all_finish(res);
            } catch (e) {
                if (!this._cancellable?.is_cancelled())
                    this._teardown(true);
                return;
            }
            this._flush();
        });
    }

    _teardown(retry) {
        const wasConnected = this._conn !== null;
        this._cancellable?.cancel();
        this._cancellable = null;
        try {
            this._conn?.close(null);
        } catch (e) {
            // ya cerrada
        }
        this._conn = null;
        this._input = null;
        this._queue = [];
        this._writing = false;
        if (wasConnected)
            this._onDisconnected?.();
        if (retry)
            this._scheduleRetry();
    }

    _scheduleRetry() {
        if (this._stopped || this._retryId)
            return;
        this._retryId = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, RECONNECT_SECONDS, () => {
            this._retryId = 0;
            if (!this._stopped)
                this._connect();
            return GLib.SOURCE_REMOVE;
        });
    }
}
