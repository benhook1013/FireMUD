"""Node-local implementation; the owner must invoke it on its one held Kind node."""

import os
import stat
from contextlib import contextmanager

from kind_receiver_lineage import VerifiedGameSessionPod
from kind_shared_backing import CATALOG_OUTPUT_CLAIM, declarations

_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC


class HeldNodeDirectories:
    """Provision only the declared paths under a trusted open fixture root.

    In the owned node, root_fd must already identify /var/lib/firemud-fixture.
    This helper neither discovers nor establishes ownership of a Docker node.
    Keep its descriptors and the exclusive node authority alive through use.
    """

    def __init__(
        self, root_fd, namespace, node, node_uid, require_held_node, *,
        signer_reader_gid, catalog_writer_uid=None,
    ):
        if type(signer_reader_gid) is not int or not 0 < signer_reader_gid < 2**32 - 1:
            raise ValueError("exact non-root signer reader group required")
        if catalog_writer_uid is not None and (
            type(catalog_writer_uid) is not int or not 0 < catalog_writer_uid < 2**32 - 1
        ):
            raise ValueError("catalog output needs the pinned nonroot Game Session UID")
        paths = declarations(namespace, node, catalog_output=catalog_writer_uid is not None)
        if not node_uid or require_held_node() != node_uid:
            raise ValueError("exclusive node authority unavailable")
        self.root = os.dup(root_fd)
        self.directory = None
        self.entries = {}
        self.paths = {
            pv["spec"]["local"]["path"]: claim["metadata"]["name"] for pv, claim in paths
        }
        uid = os.geteuid()
        gid = os.getegid()
        self.policies = {
            "authored-world-source": (uid, gid, 0o700),
            "pre-v1-jwt-secret": (uid, signer_reader_gid, 0o750),
            "pre-v1-jwks-projection": (uid, gid, 0o755),
            CATALOG_OUTPUT_CLAIM: (catalog_writer_uid, gid, 0o700),
        }
        self.namespace = namespace
        self.catalog_writer_uid = catalog_writer_uid
        self.node_uid = node_uid
        self.require_held_node = require_held_node
        try:
            self._identity(self.root)
            os.mkdir(namespace, 0o700, dir_fd=self.root)
            self.directory = os.open(namespace, _FLAGS, dir_fd=self.root)
            self._identity(self.directory)
            for name in self.paths.values():
                os.mkdir(name, 0o700, dir_fd=self.directory)
                fd = os.open(name, _FLAGS, dir_fd=self.directory)
                self.entries[name] = fd
                owner, group, mode = self.policies[name]
                self._identity(fd)
                os.fchown(fd, owner, group)
                os.fchmod(fd, mode)
                self._identity(fd, owner=owner, mode=mode, group=group)
            self._check_authority()
        except BaseException:
            self.close()
            raise

    @staticmethod
    def _identity(fd, *, owner=None, mode=0o700, group=None):
        info = os.fstat(fd)
        if (not stat.S_ISDIR(info.st_mode) or stat.S_IMODE(info.st_mode) != mode
                or info.st_uid != (os.geteuid() if owner is None else owner)
                or (group is not None and info.st_gid != group)):
            raise ValueError("directory differs from the node owner's backing policy")
        return info.st_dev, info.st_ino

    def _check_authority(self):
        if self.root is None or self.require_held_node() != self.node_uid:
            raise ValueError("exclusive node authority no longer held")
        self._identity(self.root)

    @contextmanager
    def _open_current_backing(self, name):
        self._check_authority()
        current = os.open(self.namespace, _FLAGS, dir_fd=self.root)
        try:
            if self._identity(current) != self._identity(self.directory):
                raise ValueError("fixture namespace directory changed")
            backing = os.open(name, _FLAGS, dir_fd=current)
            try:
                yield backing
            finally:
                os.close(backing)
        finally:
            os.close(current)

    def owned_backing(self, path):
        if path not in self.paths:
            raise ValueError("path outside the fixture backing roster")
        name = self.paths[path]
        owner, group, mode = self.policies[name]
        with self._open_current_backing(name) as backing:
            identity = self._identity(backing, owner=owner, mode=mode, group=group)
            if identity != self._identity(self.entries[name], owner=owner, mode=mode, group=group):
                raise ValueError("fixture backing directory changed")
            self._check_authority()
            return self.node_uid, identity

    def restore_private_catalog_mode(self, writer, *, observe_mount, verify_staged_writer):
        """Restore the authored mode after mounting and before releasing the staged writer.

        The caller proves that the exact receiver is still held at its startup marker.
        The live mount observation must come from that receiver, with (device, inode).
        """
        uid = self.catalog_writer_uid
        if (uid is None or type(writer) is not VerifiedGameSessionPod or writer.namespace != self.namespace
                or verify_staged_writer() != writer):
            raise ValueError("exact staged Game Session writer unavailable")
        name = CATALOG_OUTPUT_CLAIM
        owner, group, mode = self.policies[name]
        with self._open_current_backing(name) as backing:
            before = os.fstat(backing)
            retained = os.fstat(self.entries[name])
            identity = before.st_dev, before.st_ino
            if (identity != (retained.st_dev, retained.st_ino) or before.st_uid != uid
                    or stat.S_IMODE(before.st_mode) not in {0o700, 0o2700, 0o2770}
                    or observe_mount(writer) != identity):
                raise ValueError("mounted catalog output differs from its retained backing")
            try:
                os.stat("catalogs.json", dir_fd=backing, follow_symlinks=False)
            except FileNotFoundError:
                pass
            else:
                raise ValueError("catalog output was already published")
            self._check_authority()
            if verify_staged_writer() != writer:
                raise ValueError("staged Game Session writer changed")
            if before.st_gid != group:
                os.fchown(backing, -1, group)
            os.fchmod(backing, mode)
            if (self._identity(backing, owner=owner, mode=mode, group=group) != identity
                    or observe_mount(writer) != identity
                    or verify_staged_writer() != writer):
                raise ValueError("catalog output or staged writer changed")
            self._check_authority()
            return self.node_uid, identity

    @contextmanager
    def open_catalog_output(self):
        """Read through the currently held backing, including a post-read recheck."""
        if self.catalog_writer_uid is None:
            raise ValueError("this run has no catalog output backing")
        path = next(path for path, name in self.paths.items() if name == CATALOG_OUTPUT_CLAIM)
        identity = self.owned_backing(path)
        fd = os.dup(self.entries[CATALOG_OUTPUT_CLAIM])
        try:
            yield fd
        finally:
            os.close(fd)
            if self.owned_backing(path) != identity:
                raise ValueError("catalog output directory changed")

    def close(self):
        """Release descriptors only; terminal-proven node teardown owns deletion."""
        for fd in self.entries.values():
            os.close(fd)
        self.entries.clear()
        if self.directory is not None:
            os.close(self.directory)
            self.directory = None
        if self.root is not None:
            os.close(self.root)
            self.root = None
