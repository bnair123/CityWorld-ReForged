"""Run with python test_measurement.py."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory

import model
import telemetry


def test_windows():
    rail = [5, 64, 0, 0, 64, 0]
    records = [
        {'t': 'meta', 'wall': 0, 'platforms': [{'dim': 'world', 'id': 7, 'station': 'Town', 'name': '1'}]},
        {'t': 'arrive', 'wall': 8_000, 'train': 1, 'platform': 7},  # left-truncated call
        {'t': 'depart', 'wall': 15_000, 'train': 1, 'platform': 7},
        {'t': 'reverse', 'wall': 20_000, 'train': 1, 'rail': rail},
        {'t': 'hold_end', 'wall': 23_000, 'train': 2, 'seconds': 8, 'next': 7},
        {'t': 'reverse', 'wall': 29_000, 'train': 2, 'rail': rail[3:] + rail[:3]},
        {'t': 'arrive', 'wall': 35_000, 'train': 2, 'platform': 7},
        {'t': 'depart', 'wall': 45_000, 'train': 2, 'platform': 7},
        {'t': 'depot_out', 'wall': 70_000, 'train': 3},  # belongs to the second step only
    ]
    for record in records[1:]:
        record.update(dim='world', depot='Shed', ms=record['wall'] - 500)
    with TemporaryDirectory() as tmp:
        for filename, chunk in [('cityworld-mtr-telemetry-1.jsonl', records[:4]),
                                ('cityworld-mtr-telemetry.jsonl', records[4:])]:
            (Path(tmp) / filename).write_text(''.join(json.dumps(r) + '\n' for r in chunk), encoding='utf8')
        first, second = telemetry.measure_steps([tmp], [
            {'start_wall_ms': 10_000, 'end_wall_ms': 70_000},
            {'start_wall_ms': 70_000, 'end_wall_ms': 130_000},
        ])
    assert first['turns'][0]['per_min'] == 2
    assert first['turns'][0]['reverses_with_waiter'] == 1
    assert first['platforms'][0]['occupation_s']['n'] == 1
    assert first['platforms'][0]['p90_dwell_ceiling_calls_per_min'] == 6
    assert not first['depots']
    assert second['depots'][0]['per_min'] == 1


def test_utilisation():
    caps = {'platform': {'value': 6, 'terminal': {'value': None}}, 'depot': {'value': 3}}
    loads = {'pockets': [], 'sections': [], 'merges': [], 'depots': [{'depot': 'Shed', 'load': 1}],
             'platforms': [{'platform': '1', 'load': 3}, {'platform': '2', 'load': 9, 'reverses_on_platform': True}]}
    util = model.utilisation(caps, loads)
    assert util['binding']['platform'] == '1'
    assert util['system_factor'] == 2
    assert model.capacity_summary(util, 60)['implied_local_headway_s'] == 30
    assert util['top_utilisation'][1]['kind'] == 'depot'
    assert 'utilisation' not in loads['platforms'][1]


if __name__ == '__main__':
    test_windows()
    test_utilisation()
