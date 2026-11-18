from pathlib import Path

from app.settings import settings


def workspace_root(workspace_id: str, tenant_id: str = "local") -> Path:
    for label, value in (("tenant", tenant_id), ("workspace", workspace_id)):
        if not value or any(ch not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_" for ch in value):
            raise ValueError(f"Invalid {label} id")
    root = (settings.root_path / tenant_id / workspace_id).resolve()
    root.mkdir(parents=True, exist_ok=True)
    return root


def safe_path(workspace_id: str, relative_path: str, tenant_id: str = "local") -> Path:
    root = workspace_root(workspace_id, tenant_id)
    target = (root / relative_path).resolve()
    if target != root and root not in target.parents:
        raise ValueError("File path must stay inside the active workspace")
    return target


def list_files(workspace_id: str, path: str = "", tenant_id: str = "local") -> list[dict]:
    target = safe_path(workspace_id, path, tenant_id)
    if not target.exists():
        return []
    if not target.is_dir():
        raise ValueError("Path is not a directory")
    root = workspace_root(workspace_id, tenant_id)
    items = []
    for child in sorted(target.iterdir(), key=lambda item: (not item.is_dir(), item.name.lower())):
        if child.name.startswith(".") or child.is_symlink():
            continue
        resolved = child.resolve()
        if root not in resolved.parents and resolved != root:
            continue
        items.append({
            "name": child.name,
            "path": child.relative_to(root).as_posix(),
            "type": "directory" if child.is_dir() else "file",
            "size": child.stat().st_size if child.is_file() else None,
        })
    return items


def read_file(workspace_id: str, path: str, max_bytes: int = 1_000_000, tenant_id: str = "local") -> str:
    target = safe_path(workspace_id, path, tenant_id)
    if not target.is_file():
        raise FileNotFoundError(path)
    if target.stat().st_size > max_bytes:
        raise ValueError("File exceeds the 1 MB preview/read limit")
    return target.read_text(encoding="utf-8")


def write_file(workspace_id: str, path: str, content: str, tenant_id: str = "local") -> str:
    target = safe_path(workspace_id, path, tenant_id)
    if len(content.encode("utf-8")) > 1_000_000:
        raise ValueError("File exceeds the 1 MB write limit")
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_name(target.name + ".tmp")
    temporary.write_text(content, encoding="utf-8")
    temporary.replace(target)
    return f"Wrote {path} ({len(content.encode('utf-8'))} bytes)."


def edit_file(workspace_id: str, path: str, old_text: str, new_text: str, tenant_id: str = "local") -> str:
    current = read_file(workspace_id, path, tenant_id=tenant_id)
    matches = current.count(old_text)
    if matches != 1:
        raise ValueError(f"Expected the target text exactly once; found it {matches} times")
    return write_file(workspace_id, path, current.replace(old_text, new_text, 1), tenant_id=tenant_id)
