"""Where Chaya for Windows runs search plugins, programs strangers wrote (the phone's is `plugins/PluginBox.kt`): Python
compiled to WebAssembly, run by Wasmtime in a process of its own.

WebAssembly has no way out but what it is given, and all it is given here is Python's own library, to read, and two pipes.
Through them a plugin asks for pages, which `plugins.Pages` fetches or refuses, and tells what it found: a JSON object on
each line (`{"ask": ...}`, `{"row": ...}`, `{"over": ...}`), answered with a length (4 bytes) and that many bytes. No file, no
network, no variable of the person's, 256 MB of memory, and an end after `plugins.SECONDS`.

    python -I run.py box --cache DIR     # that process: the plugin comes in by the same pipe
"""
import json
import os
import subprocess
import sys
import tempfile
import threading
from importlib.metadata import version
from pathlib import Path

ENGINE = Path(__file__).resolve().parents[2]
HOME = ENGINE / 'box'  # python.wasm, lib/ and runner.py: `desktop/engine/prepare.py` puts them there

SECONDS = 20
START_SECONDS = 40  # the first time, Python is made ready for this processor
MOST_ROWS = 500
MOST_MEMORY = 256 << 20
# The longest a plugin says at once: a form it sends (`plugins.Pages.MOST_SENT`), written as text
LONGEST = 300_000
LATE = 3

# What is run in the box: gives the phone's own `runner.py` the `_chaya` it expects, by way of the pipes
INSIDE = '''
import io, json, sys
from types import ModuleType, SimpleNamespace
given, told = sys.stdin.buffer, sys.stdout

class Nowhere(io.TextIOBase):
    def write(self, said):
        return len(said)

def framed():
    return given.read(int.from_bytes(given.read(4), 'big'))

def tell(said):
    print(said, file=told, flush=True)

def ask(request):
    tell(json.dumps({'ask': request}))
    said = framed()
    start = 4 + int.from_bytes(said[:4], 'big')
    return SimpleNamespace(about=said[4:start].decode(), body=SimpleNamespace(to_bytes=lambda: said[start:]))

sys.stdout = Nowhere()
sys.modules['_chaya'] = chaya = ModuleType('_chaya')
chaya.ask, chaya.tell = ask, tell
wanted = json.loads(framed())
exec(compile(wanted.pop('runner'), 'runner.py', 'exec'), {'__name__': 'runner', 'plugin': wanted})
'''


class Box:
    """Runs plugins for `plugins.find`, each in a new process started with [command], which reads and tells as above."""

    def __init__(self, command, runner):
        self._command = command
        self._runner = runner

    def run(self, name, source, query, pages):
        """The rows a plugin told and what became of it, as JSON (`plugins._Boxed`)."""
        rows, over = [], None
        with subprocess.Popen(self._command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                              creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0)) as process:
            # It ends itself in time; this is for one that cannot
            watch = threading.Timer(START_SECONDS + 2 * SECONDS, process.kill)
            watch.daemon = True
            watch.start()
            try:
                _give(process, json.dumps({'runner': self._runner, 'name': name, 'source': source, 'query': query}).encode())
                while over is None and len(rows) < MOST_ROWS:
                    line = process.stdout.readline(LONGEST)
                    if not line:
                        over = 'late' if process.wait() == LATE else 'Its process ended'
                        break
                    told = _told(line)
                    if 'ask' in told:
                        _give(process, pages.answer(told['ask']))
                    elif 'row' in told:
                        rows.append(told['row'])
                    elif 'over' in told:
                        over = told['over']
                        break
            except (OSError, ValueError, TypeError, RecursionError) as error:
                over = f'It said what no plugin says ({type(error).__name__})'
            finally:
                watch.cancel()
                process.kill()
        return json.dumps({'rows': rows, 'over': over})


def here(cache_dir):
    """The box this engine carries; None when it carries none, and then no plugin is run."""
    if not (HOME / 'python.wasm').is_file():
        return None
    return Box([sys.executable, '-I', str(ENGINE / 'run.py'), 'box', '--cache', cache_dir],
               (HOME / 'runner.py').read_text(encoding='utf-8'))


def _told(line):
    """What a plugin said, if it is what `runner.py` says: one that writes to the pipe itself may say anything."""
    told = json.loads(line)  # one too long is cut, and no JSON
    if not isinstance(told, dict):
        raise TypeError('No object')
    row = told.get('row', {})
    if not isinstance(row, dict) or not isinstance(told.get('ask', ''), str):
        raise TypeError('Neither a row nor a request')
    if any(isinstance(value, (dict, list)) for value in (*row.values(), told.get('over'))):
        raise TypeError('More in it than a plugin tells')
    return told


def _give(process, said):
    process.stdin.write(len(said).to_bytes(4, 'big') + said)
    process.stdin.flush()


# --- The process itself ------------------------------------------------------------------------------------------------


def hold(cache_dir):
    """Runs the one plugin that comes in by the pipe, and ends the process."""
    import wasmtime

    config = wasmtime.Config()
    config.epoch_interruption = True
    engine = wasmtime.Engine(config)
    linker = wasmtime.Linker(engine)
    linker.define_wasi()
    store = wasmtime.Store(engine)
    store.set_limits(memory_size=MOST_MEMORY)
    store.set_epoch_deadline(1)
    inside = wasmtime.WasiConfig()
    inside.argv = ['python', '-S', '-P', '-B', '-c', INSIDE]
    inside.env = [('PYTHONHOME', '/')]
    inside.preopen_dir(str(HOME / 'lib'), '/lib/python3.14', False)
    inside.inherit_stdin()
    inside.inherit_stdout()
    store.set_wasi(inside)
    python = linker.instantiate(store, _python(wasmtime, engine, Path(cache_dir)))
    end = threading.Timer(SECONDS, engine.increment_epoch)
    end.daemon = True
    end.start()
    try:
        python.exports(store)['_start'](store)
        code = 0
    except wasmtime.ExitTrap as ended:
        code = 1 if ended.code else 0
    except wasmtime.Trap as stopped:
        code = LATE if stopped.trap_code == wasmtime.TrapCode.INTERRUPT else 1
    # At once: nothing in here is worth tidying
    os._exit(code)


def _python(wasmtime, engine, cache_dir):
    """Python for this processor: made from python.wasm once (some seconds), then kept."""
    wasm = HOME / 'python.wasm'
    kept = cache_dir / 'box' / f'{version("wasmtime")}-{wasm.stat().st_size}.cwasm'
    try:
        return wasmtime.Module.deserialize_file(engine, str(kept))
    except (wasmtime.WasmtimeError, OSError):
        pass  # there is none, or it was made for another processor
    made = wasmtime.Module.from_file(engine, str(wasm))
    try:
        kept.parent.mkdir(parents=True, exist_ok=True)
        for old in kept.parent.glob('*.cwasm'):
            old.unlink()
        # Another search may be making it too: each puts a whole one in place
        with tempfile.NamedTemporaryFile(dir=kept.parent, delete=False) as part:
            part.write(made.serialize())
        os.replace(part.name, kept)
    except OSError:
        pass  # it is made again the next time
    return made
