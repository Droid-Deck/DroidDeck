"""Check installed SDK types and bundled CLI without credentials or API calls."""
import os
from pathlib import Path
import subprocess
import threading
from unittest.mock import patch
import claude_agent_sdk as sdk
from server import ClaudeBackend, validate_request


class OfflineClient:
    def __init__(self, options):
        assert isinstance(options, sdk.ClaudeAgentOptions)
        assert options.tools == []
        assert options.setting_sources == []
        assert options.strict_mcp_config
        self.options = options
    async def __aenter__(self): return self
    async def __aexit__(self, *args): pass
    async def query(self, inputs):
        self.items = [item async for item in inputs]
        assert len(self.items) == 1
    async def receive_response(self):
        yield sdk.ResultMessage(subtype='success',duration_ms=0,duration_api_ms=0,is_error=False,
            num_turns=1,session_id='offline-only',structured_output={'answer':'offline check','sources':[],'map':None,'capture_reason':None})


def main():
    executable = Path(sdk.__file__).parent / '_bundled' / ('claude.exe' if os.name == 'nt' else 'claude')
    version = subprocess.run([str(executable),'--version'],check=True,capture_output=True,text=True,timeout=15)
    with patch.object(sdk,'ClaudeSDKClient',OfflineClient), patch.dict(os.environ,{'ANTHROPIC_API_KEY':'offline-synthetic-unused'}):
        answer = ClaudeBackend()(validate_request(dict(request_id='offline-test',game_id='steam:42',question='offline check')),threading.Event())
    assert answer['answer'] == 'offline check'
    print('SDK実型・オプション・応答解析: OK。API通信なし。')
    print('同梱CLI起動:',version.stdout.strip())


if __name__ == '__main__': main()
