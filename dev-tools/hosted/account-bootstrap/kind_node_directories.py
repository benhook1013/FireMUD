"""Node-local implementation; the owner must invoke it on its one held Kind node."""

import os
import stat

from kind_shared_backing import NAMES, declarations

_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC


class HeldNodeDirectories:
    """Provision only the three closed paths under a trusted open fixture root.

    In the owned node, root_fd must already identify /var/lib/firemud-fixture.
    This helper neither discovers nor establishes ownership of a Docker node.
    Keep its descriptors and the exclusive node authority alive through use.
    """

    def __init__(self, root_fd, namespace, node, node_uid, require_held_node):
        paths = declarations(namespace, node)
        if not node_uid or require_held_node() != node_uid:
            raise ValueError("exclusive node authority unavailable")
        self.root = os.dup(root_fd)
        self.directory = None
        self.entries = {}
        self.paths = dict(zip((pv["spec"]["local"]["path"] for pv, _ in paths), NAMES))
        self.namespace = namespace
        self.node_uid = node_uid
        self.require_held_node = require_held_node
        try:
            self._identity(self.root)
            os.mkdir(namespace, 0o700, dir_fd=self.root)
            self.directory = os.open(namespace, _FLAGS, dir_fd=self.root)
            self._identity(self.directory)
            for name in NAMES:
                os.mkdir(name, 0o700, dir_fd=self.directory)
                fd = os.open(name, _FLAGS, dir_fd=self.directory)
                self.entries[name] = fd
                self._identity(fd)
            self._check_authority()
        except BaseException:
            self.close()
            raise

    @staticmethod
    def _identity(fd):
        info = os.fstat(fd)
        if not stat.S_ISDIR(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o700 or info.st_uid != os.geteuid():
            raise ValueError("directory is not private to the node owner")
        return info.st_dev, info.st_ino

    def _check_authority(self):
        if self.root is None or self.require_held_node() != self.node_uid:
            raise ValueError("exclusive node authority no longer held")
        self._identity(self.root)

    def owned_backing(self, path):
        self._check_authority()
        if path not in self.paths:
            raise ValueError("path outside the fixture backing roster")
        name = self.paths[path]
        current = os.open(self.namespace, _FLAGS, dir_fd=self.root)
        try:
            if self._identity(current) != self._identity(self.directory):
                raise ValueError("fixture namespace directory changed")
            backing = os.open(name, _FLAGS, dir_fd=current)
            try:
                identity = self._identity(backing)
                if identity != self._identity(self.entries[name]):
                    raise ValueError("fixture backing directory changed")
                self._check_authority()
                return self.node_uid, identity
            finally:
                os.close(backing)
        finally:
            os.close(current)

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
