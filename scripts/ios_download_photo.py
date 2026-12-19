#!/usr/bin/env python3
"""
Download a single photo from iOS device via AFC service.
Usage: ios_download_photo.py <device_path> <local_path> [serial]
"""
import asyncio
import sys
from pymobiledevice3.services.afc import AfcService
from pymobiledevice3.lockdown import create_using_usbmux

async def download(device_path: str, local_path: str, serial: str = None):
    lockdown = await create_using_usbmux(serial=serial)
    afc = AfcService(lockdown)

    data = await afc.get_file_contents(device_path)
    with open(local_path, 'wb') as f:
        f.write(data)
    print(f'OK: {len(data)} bytes -> {local_path}')

if __name__ == '__main__':
    if len(sys.argv) < 3:
        print('Usage: ios_download_photo.py <device_path> <local_path> [serial]', file=sys.stderr)
        sys.exit(1)
    device_path = sys.argv[1]
    local_path = sys.argv[2]
    serial = sys.argv[3] if len(sys.argv) > 3 else None
    asyncio.run(download(device_path, local_path, serial))
