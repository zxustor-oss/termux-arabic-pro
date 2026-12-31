#!/data/data/com.termux/files/usr/bin/bash
set -e
export PYTHONUTF8=1
mkdir -p "$HOME/eng_workspace"/{entities,domains,organizations,infrastructure,evidence,reports,exports}
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
if [ "$SCRIPT_DIR/eng_hub.py" != "$HOME/eng_workspace/eng_hub.py" ] && [ -f "$SCRIPT_DIR/eng_hub.py" ]; then
    cp -f "$SCRIPT_DIR/eng_hub.py" "$HOME/eng_workspace/eng_hub.py"
fi
chmod +x "$HOME/eng_workspace/eng_hub.py"

if [ -n "${PREFIX:-}" ] && [ -d "$PREFIX/bin" ]; then
    cat > "$PREFIX/bin/eng-hub" <<'WRAPPER'
#!/data/data/com.termux/files/usr/bin/sh
export PYTHONUTF8=1
exec python3 "$HOME/eng_workspace/eng_hub.py" "$@"
WRAPPER
    chmod +x "$PREFIX/bin/eng-hub"
fi

if command -v python3 >/dev/null 2>&1; then
    python3 "$HOME/eng_workspace/eng_hub.py" init
    echo "Engineers Toolkit ready in $HOME/eng_workspace (command: eng-hub)"
else
    echo "python3 is not installed yet. Run: pkg update && pkg install -y python"
    echo "Toolkit files staged in $HOME/eng_workspace"
fi
