"""Which copy of yt-dlp, yt-dlp-ejs and gallery-dl the engine imports.

The app carries its own copy. Newer ones fetched from PyPI (`EngineUpdater` in Kotlin) are kept as compiled
zips, and `EngineSets` puts the chosen ones at the front of `sys.path` with `use` before anything imports
yt_dlp. Imported modules cannot be swapped safely while they run, so this happens when the engine starts;
`drop` exists for a set that fails its first check, before any lookup has used it.

Nothing here imports the engine's packages, so it is safe to load first.
"""
import importlib
import importlib.abc
import importlib.util
import marshal
import os
import sys
import zipfile
import zipimport

# The top-level modules that come from the engine's packages, and the modules of ours that import them.
_PACKAGES = ('yt_dlp', 'yt_dlp_ejs', 'gallery_dl')
_KEEP = ('chaya_engine', 'chaya_engine.paths')
_NATIVE_EXTENSIONS = ('.so', '.pyd', '.dll', '.dylib')
_MAX_ENTRY_BYTES = 16 * 1024 * 1024
_MAX_TOTAL_BYTES = 100 * 1024 * 1024
_READ_CHUNK_BYTES = 64 * 1024

_active = []
_finder = None


class _EngineFinder(importlib.abc.MetaPathFinder):
    """Resolves only the engine's own packages from updated archives, never chaya_engine, stdlib, or other libraries."""

    def __init__(self, archives):
        self._archives = tuple(str(path) for path in archives)
        self._importers = {}
        self._roots = [self._get_importer(path) for path in self._archives]

    def _get_importer(self, path):
        importer = self._importers.get(path)
        if importer is None:
            importer = zipimport.zipimporter(path)
            self._importers[path] = importer
        return importer

    def _owns(self, entry):
        for archive in self._archives:
            if entry == archive or entry.startswith(archive + os.sep) or entry.startswith(archive + '/'):
                return True
        return False

    def find_spec(self, fullname, path=None, target=None):
        if fullname.split('.', 1)[0] not in _PACKAGES:
            return None
        if path is None:
            for importer in self._roots:
                spec = importer.find_spec(fullname, target)
                if spec is not None:
                    return spec
            return None
        for entry in path:
            if self._owns(entry):
                try:
                    spec = self._get_importer(entry).find_spec(fullname, target)
                except zipimport.ZipImportError:
                    continue
                if spec is not None:
                    return spec
        return None

    def invalidate_caches(self):
        for importer in self._importers.values():
            importer.invalidate_caches()


def use(files):
    """Installs a scoped finder for [files] (compiled zips, or wheels) ahead of the bundled copy, in the order
    given, and forgets every engine module already imported, so the next import comes from them."""
    global _finder
    drop()
    archives = [str(f) for f in files]
    if archives:
        finder = _EngineFinder(archives)
        sys.meta_path.insert(0, finder)
        _finder = finder
        _active[:] = archives
    importlib.invalidate_caches()


def drop():
    """Removes the scoped finder `use` installed and forgets the engine's modules: the next import uses the
    copy in the app."""
    global _finder
    if _finder is not None:
        while _finder in sys.meta_path:
            sys.meta_path.remove(_finder)
        _finder._importers.clear()
        _finder._roots.clear()
        _finder = None
    for path in _active:
        for key in list(sys.path_importer_cache):
            if key == path or key.startswith(path + os.sep) or key.startswith(path + '/'):
                sys.path_importer_cache.pop(key, None)
        zipimport._zip_directory_cache.pop(path, None)  # noqa: SLF001 - a replaced file must be read again
    _active.clear()
    for name in list(sys.modules):
        if _is_engine_module(name):
            del sys.modules[name]
            # `from . import x` takes a submodule bound on its package (chaya_engine, which stays) without importing
            # it again, which would leave the solver registered with the yt-dlp just forgotten.
            parent, _, child = name.rpartition('.')
            if parent in sys.modules and not _is_engine_module(parent) and hasattr(sys.modules[parent], child):
                delattr(sys.modules[parent], child)
    importlib.invalidate_caches()


def active():
    """The files in use, in order; empty while the copy in the app is used."""
    return list(_active)


def _is_engine_module(name):
    if name.split('.')[0] in _PACKAGES:
        return True
    return name.startswith('chaya_engine.') and name not in _KEEP


def _is_native_binary(entry_name):
    file_name = entry_name.rsplit('/', 1)[-1].lower()
    if file_name.endswith(_NATIVE_EXTENSIONS):
        return True
    so_index = file_name.find('.so.')
    if so_index > 0:
        suffix = file_name[so_index + 4:]
        if suffix and all(ch in '0123456789.' for ch in suffix) and any('0' <= ch <= '9' for ch in suffix):
            return True
    return False


def _read_bounded(source, info, total_bytes):
    if info.file_size > _MAX_ENTRY_BYTES:
        raise ValueError(f'wheel entry exceeds size limit: {info.filename}')
    chunks = []
    entry_bytes = 0
    with source.open(info) as stream:
        while True:
            chunk = stream.read(_READ_CHUNK_BYTES)
            if not chunk:
                break
            entry_bytes += len(chunk)
            total_bytes += len(chunk)
            if entry_bytes > _MAX_ENTRY_BYTES:
                raise ValueError(f'wheel entry exceeds size limit: {info.filename}')
            if total_bytes > _MAX_TOTAL_BYTES:
                raise ValueError('wheel uncompressed size exceeds limit')
            chunks.append(chunk)
    return b''.join(chunks), total_bytes


def compile_wheel(wheel, out, expected_module):
    """Writes [out], a zip holding [wheel]'s [expected_module] package compiled for this Python, so it loads as fast
    as the app's own copy (a wheel's sources would be compiled again on every start). Other files inside
    [expected_module], such as yt-dlp-ejs's scripts, are copied as they are. The wheel's metadata and data folders
    are validated and left out."""
    if expected_module not in _PACKAGES:
        raise ValueError(f'unexpected engine module: {expected_module}')

    seen = set()
    dist_info_dir = None
    data_dir = None
    has_init = False
    total_bytes = 0
    try:
        with zipfile.ZipFile(wheel) as source, zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as target:
            for info in source.infolist():
                name = info.filename
                if not name or name.startswith('/') or '\\' in name or '\x00' in name:
                    raise ValueError(f'unsafe wheel entry path: {name!r}')
                if name in seen:
                    raise ValueError(f'duplicate wheel entry: {name}')
                seen.add(name)

                is_dir = info.is_dir()
                normalized = name[:-1] if is_dir and name.endswith('/') else name
                parts = normalized.split('/')
                if any(part in ('', '.', '..') for part in parts):
                    raise ValueError(f'unsafe wheel entry path: {name!r}')
                if not is_dir and len(parts) < 2:
                    raise ValueError(f'disallowed root entry in wheel: {name}')

                top = parts[0]
                if top == expected_module:
                    skip = is_dir
                elif top.endswith('.dist-info'):
                    if dist_info_dir is None:
                        dist_info_dir = top
                    elif dist_info_dir != top:
                        raise ValueError(f'multiple dist-info directories in wheel: {top}')
                    skip = True
                elif top.endswith('.data'):
                    if data_dir is None:
                        data_dir = top
                    elif data_dir != top:
                        raise ValueError(f'multiple data directories in wheel: {top}')
                    skip = True
                else:
                    raise ValueError(f'disallowed module or path in wheel: {name}')

                if not is_dir and _is_native_binary(name):
                    raise ValueError(f'native binary in wheel: {name}')

                if not is_dir:
                    data, total_bytes = _read_bounded(source, info, total_bytes)
                else:
                    data = None

                if skip:
                    continue

                if name == f'{expected_module}/__init__.py':
                    has_init = True

                if name.endswith('.py'):
                    code = compile(data, name, 'exec', dont_inherit=True, optimize=0)
                    # A .pyc with no source beside it: a timestamp header of zeros, which is never checked.
                    target.writestr(name + 'c', importlib.util.MAGIC_NUMBER + bytes(12) + marshal.dumps(code))
                else:
                    target.writestr(name, data)

            if data_dir is not None and dist_info_dir is not None:
                if data_dir.removesuffix('.data') != dist_info_dir.removesuffix('.dist-info'):
                    raise ValueError(f'mismatched data directory in wheel: {data_dir}')
            if not has_init:
                raise ValueError(f'wheel lacks {expected_module}/__init__.py')
    except Exception:
        if os.path.exists(out):
            os.remove(out)
        raise


def installed_version(name):
    """The version of the library [name] (as PyPI names it) inside the app, or None when it has none."""
    from importlib import metadata

    try:
        return metadata.version(name)
    except Exception:  # noqa: BLE001 - not installed, or installed without metadata
        pass
    module = name.replace('-', '_').lower()
    try:
        return getattr(importlib.import_module(module), '__version__', None)
    except ImportError:
        return None
