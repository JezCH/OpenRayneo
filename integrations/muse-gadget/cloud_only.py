# SPDX-License-Identifier: Apache-2.0
"""Optional replacement for the official SDK run service, for cloud work only.
Use an already paired restricted non-root account. No installation or pairing.
"""
import os
import re
import stat
from pathlib import Path

from musegadget import config, identity, muse_api
from musegadget.executor import Account
from musegadget.link_client import Outcome
from musegadget.service import Service, run_service


class NoHostExecutor:
    def __init__(self, account):
        self.account = account

    def specs(self, **metadata):
        return {}

    def run(self, command, params, timeout_ms=None):
        return {'ok': False, 'error': 'EDITH cloud-only: local commands disabled'}


class CloudOnlyService(Service):
    def __init__(self, *, identity, executor, sdk_token, vm_id, owner):
        super().__init__(identity=identity, executor=executor, sdk_token=sdk_token,
                         display_name='EDITH Cloud Bridge', model_id='edith-cloud-bridge',
                         model_name='EDITH Cloud Bridge', guide=None)
        self.expected_vm = vm_id
        self.expected_owner = owner

    def run_command(self, name, params, timeout_ms=None):
        # Do not trust the server to invoke only advertised commands.
        return {'ok': False, 'error': 'EDITH cloud-only: local commands disabled'}

    async def serve(self, session, vm, stop):
        # The base service may select a fallback VM. Refuse before session.run,
        # which opens the connection and registers this device.
        if (muse_api.vm_session_id(vm) != self.expected_vm
                or not config.pairing_is(self.expected_owner)):
            self.stop()
            return Outcome.STOPPED
        return await super().serve(session, vm, stop)


def private_directory(path):
    if not path.is_absolute() or path.resolve() != path:
        raise ValueError('Use an absolute, non-symlink private directory')
    info = path.stat()
    if (not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid()
            or stat.S_IMODE(info.st_mode) & 0o077):
        raise ValueError('Private directory must be owned by the current account')


def main():
    if os.geteuid() == 0:
        raise SystemExit('Use the already authorized restricted non-root account')
    vm_id = os.environ.get('EDITH_MUSE_HISTORY_VM_ID', '').strip()
    if not vm_id or not os.environ.get('MUSEGADGET_STATE_DIR') or not os.environ.get('MUSEGADGET_SOCKET'):
        raise SystemExit('Set exact VM and existing private SDK state/socket paths')
    state = config.state_dir()
    sock = config.socket_path()
    private_directory(state)
    private_directory(sock.parent)
    if not sock.is_absolute() or os.path.lexists(sock):
        raise SystemExit('Choose an unused private absolute socket; do not replace an existing service')
    pairing = config.load_json(config.PAIRING_FILE)
    if config.pairing_problem(pairing) is not None:
        raise SystemExit('An existing valid SDK pairing is required')
    owner = config.pairing_owner(pairing)
    if not isinstance(owner, str) or not owner or not config.pairing_is(owner):
        raise SystemExit('Current pairing owner cannot be established')
    saved = config.load_json(config.IDENTITY_FILE) or {}
    mac = saved.get('mac')
    if not isinstance(mac, str) or not re.fullmatch(r'[0-9a-f]{2}(:[0-9a-f]{2}){5}', mac):
        raise SystemExit('Existing SDK identity required; no new identity created')
    device = identity.Identity(mac).for_pairing(pairing)
    account = Account.current()
    token = config.sdk_token()
    if not config.pairing_is(owner):
        raise SystemExit('Pairing changed before startup')

    def make_service(**kwargs):
        return CloudOnlyService(**kwargs, vm_id=vm_id, owner=owner)

    # SDK owns reconnect, token rotation, local socket and shutdown. No shell
    # executor or drop-ins are loaded by EDITH. The operator must stop the
    # other service for this identity first; the adapter never stops it.
    run_service(device, NoHostExecutor(account), token, make_service=make_service)


if __name__ == '__main__':
    main()
