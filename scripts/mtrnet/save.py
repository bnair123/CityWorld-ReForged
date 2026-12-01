"""Read an MTR 4 save (``<world>/mtr/minecraft/overworld``) into plain dicts, cached as a pickle.

The save is one MessagePack file per object, sharded in hex folders: rails, platforms, sidings, stations, depots,
routes. Reading BypassCity's 36k rails takes about a minute, so the result is cached next to the output and reused
while no folder in the save has changed.
"""
import glob
import os
import pickle

from msgpack_lite import unpack

KINDS = ('rails', 'platforms', 'sidings', 'stations', 'depots', 'routes')


def _stamp(save_dir):
    stamp = []
    for kind in KINDS:
        d = os.path.join(save_dir, kind)
        subs = glob.glob(os.path.join(d, '*'))
        stamp.append((kind, len(subs), max([os.path.getmtime(s) for s in subs] + [0])))
    return stamp


def load(save_dir, cache_dir):
    """The save as {kind: [record, ...]}; reads the cache when the save has not changed since."""
    os.makedirs(cache_dir, exist_ok=True)
    cache = os.path.join(cache_dir, 'mtr-save.pkl')
    stamp = _stamp(save_dir)
    if os.path.exists(cache):
        with open(cache, 'rb') as f:
            cached = pickle.load(f)
        if cached.get('stamp') == stamp and cached.get('save_dir') == os.path.abspath(save_dir):
            return cached['db']
    db = {}
    for kind in KINDS:
        recs = []
        for path in glob.glob(os.path.join(save_dir, kind, '*', '*')):
            with open(path, 'rb') as f:
                recs.append(unpack(f.read()))
        db[kind] = recs
    with open(cache, 'wb') as f:
        pickle.dump({'stamp': stamp, 'save_dir': os.path.abspath(save_dir), 'db': db}, f)
    return db
