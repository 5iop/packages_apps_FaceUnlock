#!/usr/bin/env python3
"""Replay pinned patches in temporary indexes before touching any checkout."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile

DATA = Path(__file__).resolve().parent / 'lineage-23.2'


def git(repo, *args, env=None):
    return subprocess.check_output(['git', *args], cwd=repo, env=env, text=True).strip()


def check(repo, spec, dry_run):
    if Path(git(repo, 'rev-parse', '--show-toplevel')) != repo:
        raise SystemExit(f'Not a standalone checkout: {repo}')
    patches = [DATA / name for name in spec['patches']]
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(tmp) / 'index'))
        git(repo, 'read-tree', spec['base'], env=env)
        for patch in patches:
            git(repo, 'apply', '--cached', patch, env=env)
        if git(repo, 'write-tree', env=env) != spec['tree']:
            raise SystemExit(f'{repo}: replay tree mismatch')
    tree = git(repo, 'rev-parse', 'HEAD^{tree}')
    dirty = git(repo, 'status', '--porcelain', '--untracked-files=all')
    if tree == spec['tree']:
        print(repo, 'already integrated at HEAD', '(local edits not verified)' if dirty else '')
        return
    if git(repo, 'rev-parse', 'HEAD') != spec['base'] or dirty:
        raise SystemExit(f'{repo}: require clean pinned baseline {spec["base"]}')
    if not dry_run:
        git(repo, 'symbolic-ref', '--short', 'HEAD')
        git(repo, 'var', 'GIT_COMMITTER_IDENT')
    print(repo, 'ready')
    return patches


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('mode', choices=['check', 'apply', 'verify'])
    parser.add_argument('--root', type=Path, default=Path.cwd())
    args = parser.parse_args()
    pending = []
    for name, spec in json.loads((DATA / 'manifest.json').read_text()).items():
        repo = args.root.resolve() / name
        patches = check(repo, spec, args.mode != 'apply')
        if patches:
            pending.append((repo, spec, patches))
    if args.mode == 'verify' and pending:
        raise SystemExit('Integration incomplete')
    if args.mode == 'apply':
        for repo, spec, patches in pending:
            if check(repo, spec, False):
                git(repo, 'am', *patches)
                if git(repo, 'rev-parse', 'HEAD^{tree}') != spec['tree']:
                    raise SystemExit(f'{repo}: unexpected result; inspect HEAD')
                print(repo, 'integrated')


if __name__ == '__main__':
    main()
