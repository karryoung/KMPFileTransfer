#!/usr/bin/env python3
"""
iOS DCIM photo lister using pymobiledevice3 AFC service.
Outputs: path|size|mtime per photo (pipe-delimited).
"""
import asyncio
import sys
from pymobiledevice3.services.afc import AfcService
from pymobiledevice3.lockdown import create_using_usbmux

async def list_photos(serial: str = None):
    lockdown = await create_using_usbmux(serial=serial)
    afc = AfcService(lockdown)

    files = []
    await _walk(afc, '/DCIM', files)

    count = 0
    for entry, info in files:
        name = entry.rsplit('/', 1)[-1]
        size = info.get('st_size', 0)
        mtime = info.get('st_mtime', 0)
        if hasattr(mtime, 'timestamp'):
            mtime_ms = int(mtime.timestamp() * 1000)
        elif isinstance(mtime, (int, float)):
            if mtime > 1e15:
                mtime = mtime // 1_000_000_000
            mtime_ms = int(mtime * 1000) if mtime < 1e12 else int(mtime)
        else:
            mtime_ms = 0
        print(f'{entry}|{name}|{size}|{mtime_ms}')
        count += 1

    print(f'# Total: {count} files', file=sys.stderr)

async def _walk(afc, path, results):
    """Recursively walk directory, collecting (path, stat_info) tuples."""
    try:
        entries = await afc.listdir(path)
    except Exception as e:
        print(f'# listdir error {path}: {e}', file=sys.stderr)
        return
    for name in entries:
        if name in ('.', '..'):
            continue
        full = f'{path}/{name}'
        try:
            info = await afc.stat(full)
            fmt = info.get('st_ifmt', '')
            if fmt == 'S_IFDIR':
                await _walk(afc, full, results)
            elif fmt == 'S_IFREG':
                results.append((full, info))
        except Exception as e:
            print(f'# stat error {full}: {e}', file=sys.stderr)

if __name__ == '__main__':
    serial = sys.argv[1] if len(sys.argv) > 1 else None
    asyncio.run(list_photos(serial))
