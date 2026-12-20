import asyncio
import json
import sys

from gamdl.api import AppleMusicApi
from gamdl.exceptions import GamdlError


def emit(line):
    sys.stdout.write(line + "\n")
    sys.stdout.flush()


def read_line():
    line = sys.stdin.readline()
    if not line:
        raise EOFError
    return line.rstrip("\r\n")


async def sign_in(path, again):
    payload = json.loads(await asyncio.to_thread(read_line))
    email = str(payload.get("email") or "")
    password = str(payload.get("password") or "")

    def credentials():
        return email, password

    async def two_factor():
        emit("NEED_CODE")
        return await asyncio.to_thread(read_line)

    async with await AppleMusicApi.from_apple_auth(
        path,
        get_credentials=credentials,
        get_2fa_code=two_factor,
        sign_in_again=again,
        storefront=None,
        language="en-US",
    ):
        pass


async def run(mode, path):
    if mode == "sign-in":
        await sign_in(path, False)
    elif mode == "sign-in-again":
        await sign_in(path, True)
    elif mode == "logout":
        await AppleMusicApi.logout_apple_auth(path)
    else:
        raise ValueError(mode)


def main():
    if len(sys.argv) != 3:
        emit("ERROR Usage: sign_in.py sign-in|sign-in-again|logout <account file>")
        return 1
    try:
        asyncio.run(run(sys.argv[1], sys.argv[2]))
    except GamdlError as error:
        emit("ERROR " + " ".join(str(error).split()))
        return 1
    except EOFError:
        emit("ERROR Input closed")
        return 1
    except Exception as error:
        emit("ERROR " + type(error).__name__)
        return 1
    emit("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
