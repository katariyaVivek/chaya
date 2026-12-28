"""Contract tests for .github/workflows/desktop.yml."""
from __future__ import annotations

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / '.github' / 'workflows'
DESKTOP_YML = WORKFLOWS / 'desktop.yml'


def _job_block(workflow_text: str, job_name: str) -> str:
    """Return the YAML slice for a single top-level job under `jobs:`."""
    match = re.search(rf'^  {re.escape(job_name)}:\s*$', workflow_text, re.M)
    assert match, f'Job {job_name!r} not found'
    rest = workflow_text[match.start():]
    next_job = re.search(r'\n  [A-Za-z0-9_-]+:\s*\n', rest[1:])
    return rest[:next_job.start() + 1] if next_job else rest


def _step_blocks(job_text: str) -> list[str]:
    """Return each step block under `steps:` within a job."""
    steps_match = re.search(r'^    steps:\s*$', job_text, re.M)
    if not steps_match:
        return []
    rest = job_text[steps_match.end():]
    starts = [m.start() for m in re.finditer(r'^      - ', rest, re.M)]
    blocks: list[str] = []
    for idx, start in enumerate(starts):
        end = starts[idx + 1] if idx + 1 < len(starts) else len(rest)
        blocks.append(rest[start:end])
    return blocks


def _with_block(step_text: str) -> str:
    """Return the indented `with:` mapping inside a single step block."""
    match = re.search(r'^(\s+)with:\s*$', step_text, re.M)
    if not match:
        return ''
    indent = len(match.group(1))
    lines: list[str] = []
    for line in step_text[match.end():].splitlines()[1:]:
        if line.strip() and len(line) - len(line.lstrip()) <= indent:
            break
        lines.append(line)
    return '\n'.join(lines)


def _vulkan_lavapipe_steps(workflow_text: str) -> list[str]:
    """Return all step blocks invoking jakoch/install-vulkan-sdk-action with install_lavapipe: true."""
    matched: list[str] = []
    for step in _step_blocks(workflow_text):
        if not re.search(r'^\s+uses:\s*jakoch/install-vulkan-sdk-action@', step, re.M):
            continue
        with_section = _with_block(step)
        if re.search(r'^\s+install_lavapipe:\s*true\s*$', with_section, re.M):
            matched.append(step)
    return matched


def test_windows_vulkan_lavapipe_step_passes_github_token():
    block = _job_block(DESKTOP_YML.read_text(encoding='utf-8'), 'windows')
    vulkan_steps = _vulkan_lavapipe_steps(block)
    assert vulkan_steps, (
        'desktop.yml:windows must invoke jakoch/install-vulkan-sdk-action with install_lavapipe: true'
    )
    for step in vulkan_steps:
        with_section = _with_block(step)
        assert re.search(
            r'^\s+github_token:\s*\$\{\{\s*secrets\.GITHUB_TOKEN\s*\}\}\s*$',
            with_section,
            re.M,
        ), (
            'desktop.yml:windows Install Vulkan, with Lavapipe step must pass '
            'github_token: ${{ secrets.GITHUB_TOKEN }} to avoid unauthenticated GitHub API rate limits'
        )


def test_windows_job_keeps_existing_read_only_permissions():
    block = _job_block(DESKTOP_YML.read_text(encoding='utf-8'), 'windows')
    perm_match = re.search(r'^    permissions:\s*\n((?:      .+\n)+)', block, re.M)
    assert perm_match, 'desktop.yml:windows must declare permissions'
    perms = perm_match.group(1)
    assert re.search(r'^\s+contents:\s*read\s*$', perms, re.M)
    assert re.search(r'^\s+actions:\s*read\s*$', perms, re.M)
    assert 'write' not in perms


def test_every_workflow_vulkan_lavapipe_step_passes_github_token():
    checked = 0
    for workflow_path in sorted(WORKFLOWS.glob('*.yml')):
        text = workflow_path.read_text(encoding='utf-8')
        for job_match in re.finditer(r'^  ([A-Za-z0-9_-]+):\s*$', text, re.M):
            job_name = job_match.group(1)
            job_block = _job_block(text, job_name)
            for step in _vulkan_lavapipe_steps(job_block):
                checked += 1
                with_section = _with_block(step)
                assert re.search(
                    r'^\s+github_token:\s*\$\{\{\s*secrets\.GITHUB_TOKEN\s*\}\}\s*$',
                    with_section,
                    re.M,
                ), (
                    f'{workflow_path.name}:{job_name} invokes jakoch/install-vulkan-sdk-action '
                    'with install_lavapipe: true without github_token: ${{ secrets.GITHUB_TOKEN }}'
                )
    assert checked >= 1, 'Expected at least one jakoch/install-vulkan-sdk-action step with install_lavapipe: true'
