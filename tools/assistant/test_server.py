import json
import threading
import time
import unittest
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from server import AssistantService, ApiError, make_server, validate_answer, validate_request


def request(**changes):
    value = dict(request_id='r1', game_id='steam:42', conversation_id='c1', permission_epoch=1,
                 question='Where is the cave?', allow_search=False, history=[])
    value.update(changes)
    return value


class ServiceTests(unittest.TestCase):
    def test_duplicate_returns_original_without_new_agent_run(self):
        calls = []
        service = AssistantService(lambda r, stop: calls.append(r) or {'answer': 'North', 'sources': []})
        first = service.submit(request(), wait=True)
        self.assertEqual('completed', first['status'])
        self.assertEqual('North', first['answer'])
        self.assertEqual(first, service.submit(request(), wait=True))
        self.assertEqual(1, len(calls))
        with self.assertRaises(ApiError) as caught:
            service.submit(request(question='Different'))
        self.assertEqual(409, caught.exception.status)

    def test_cancel_drops_late_answer(self):
        entered, release = threading.Event(), threading.Event()
        def backend(r, stop):
            entered.set()
            release.wait(2)
            return {'answer': 'Late', 'sources': []}
        service = AssistantService(backend)
        service.submit(request())
        self.assertTrue(entered.wait(1))
        self.assertEqual('cancelled', service.cancel('r1')['status'])
        release.set()
        time.sleep(.03)
        self.assertNotIn('answer', service.get('r1'))
        self.assertEqual('cancelled', service.get('r1')['status'])

    def test_permission_revoke_and_game_change_cancel_old_request(self):
        release = threading.Event()
        service = AssistantService(lambda r, stop: release.wait(2) or {'answer': 'late', 'sources': []})
        service.submit(request())
        service.context('c1', 'steam:43', 2)
        self.assertEqual('cancelled', service.get('r1')['status'])
        with self.assertRaises(ApiError) as caught:
            service.submit(request(request_id='r2'))
        self.assertEqual('stale_context', caught.exception.code)
        release.set()

    def test_failed_backend_is_safe_error_and_not_retried(self):
        def backend(r, stop):
            raise RuntimeError('private credential should never leak')
        service = AssistantService(backend)
        result = service.submit(request(), wait=True)
        self.assertEqual('failed', result['status'])
        self.assertEqual('assistant_failed', result['error'])
        self.assertNotIn('private', json.dumps(result))

    def test_invalid_and_stale_capture_never_reaches_backend(self):
        for screenshot in [dict(mime_type='image/png',data_base64='bad'),
                           dict(mime_type='image/png',data_base64='aGVsbG8=',width=1,height=1,
                                captured_at=0,game_id='steam:42',permission_epoch=1)]:
            with self.assertRaises(ApiError):
                validate_request(request(screenshot=screenshot))

    def test_map_requires_registered_original_and_valid_pin(self):
        catalog = {'m1': dict(game_id='steam:42',image_url='https://maps.example/map.png',
                              source_url='https://maps.example/page',title='Real map',width=400,height=300)}
        answer = validate_answer(dict(answer='Here',sources=[],map=dict(map_id='m1',pins=[
            dict(x=.2,y=.5,label='Candidate',kind='candidate',source_url='https://maps.example/page')])),
            request(),catalog)
        self.assertEqual('https://maps.example/map.png', answer['map']['image_url'])
        for patch in [dict(map_id='invented',pins=[]),dict(map_id='m1',pins=[dict(x=2,y=.5,label='X',kind='candidate')])]:
            with self.assertRaises(ApiError):
                validate_answer(dict(answer='Here',sources=[],map=patch),request(),catalog)

    def test_http_requires_auth_and_supports_sync_and_lookup(self):
        service = AssistantService(lambda r, stop: {'answer':'North','sources':[]})
        with self.assertRaises(ValueError):
            make_server('127.0.0.1',0,'',service)
        server = make_server('127.0.0.1',0,'test-token-not-a-secret',service)
        thread = threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        base = 'http://127.0.0.1:' + str(server.server_port)
        try:
            with self.assertRaises(HTTPError) as caught:
                urlopen(Request(base+'/v1/chat',data=b'{}',headers={'Content-Type':'application/json'}))
            self.assertEqual(401,caught.exception.code)
            headers={'Content-Type':'application/json','Authorization':'Bearer test-token-not-a-secret'}
            with urlopen(Request(base+'/v1/chat',data=json.dumps(request()).encode(),headers=headers)) as reply:
                self.assertEqual('North',json.load(reply)['answer'])
            with urlopen(Request(base+'/v1/requests/r1',headers=headers)) as reply:
                self.assertEqual('completed',json.load(reply)['status'])
        finally:
            server.shutdown()
            server.server_close()


class GameNameValidationTests(unittest.TestCase):
    def test_game_name_is_optional_and_bounded_text(self):
        self.assertEqual('Real title',validate_request(request(game_name='Real title'))['game_name'])
        validate_request(request())
        for bad in [None,42,'x'*501]:
            with self.assertRaises(ApiError):
                validate_request(request(game_name=bad))

class CancellationRegistrationRaceTests(unittest.TestCase):
    def test_cancel_before_registration_blocks_later_backend_start(self):
        from unittest.mock import patch
        validated, release = threading.Event(), threading.Event()
        calls, outcomes = [], []
        service = AssistantService(lambda r, stop: calls.append(r) or {'answer':'too late','sources':[]})
        real_validate = validate_request
        def gated_validate(value):
            result = real_validate(value)
            validated.set()
            if not release.wait(2):
                raise RuntimeError('test gate timed out')
            return result
        with patch('server.validate_request',side_effect=gated_validate):
            worker = threading.Thread(target=lambda: outcomes.append(service.submit(request(),wait=True)))
            worker.start()
            self.assertTrue(validated.wait(1))
            try:
                cancelled = service.cancel('r1')
                self.assertEqual('cancelled',cancelled['status'])
            finally:
                release.set()
                worker.join(2)
        self.assertFalse(worker.is_alive())
        self.assertEqual('cancelled',outcomes[0]['status'])
        self.assertEqual('steam:42',outcomes[0]['game_id'])
        self.assertEqual([],calls)
        self.assertEqual(outcomes[0],service.submit(request(),wait=True))
        with self.assertRaises(ApiError) as caught:
            service.submit(request(question='changed'))
        self.assertEqual(409,caught.exception.status)

    def test_unknown_cancellations_share_record_capacity_and_validate_ids(self):
        service = AssistantService(lambda r, stop: {},limit=1)
        self.assertEqual('cancelled',service.cancel('r1')['status'])
        service.context('c1','steam:42',1)
        self.assertEqual('cancelled',service.cancel('r1')['status'])
        with self.assertRaises(ApiError) as caught:
            service.cancel('r2')
        self.assertEqual(503,caught.exception.status)
        with self.assertRaises(ApiError) as caught:
            service.cancel('../invalid')
        self.assertEqual(400,caught.exception.status)

if __name__ == '__main__':
    unittest.main()

class SdkBoundaryTests(unittest.TestCase):
    def test_sdk_receives_image_and_only_scoped_tools_without_live_api(self):
        import asyncio
        import base64
        import os
        import sys
        import types
        from unittest.mock import patch
        from server import ClaudeBackend
        seen = {}
        class Options:
            def __init__(self, **kwargs):
                if 'tools' in kwargs:
                    seen['options'] = kwargs
                self.hooks = kwargs.get('hooks')
        class Allow:
            def __init__(self, **kwargs):
                self.updated_input = kwargs.get('updated_input')
        class Deny:
            def __init__(self, **kwargs):
                pass
        class Result:
            is_error = False
            structured_output = {'answer':'No known location','sources':[],'map':None}
        class Client:
            def __init__(self, options):
                pass
            async def __aenter__(self):
                return self
            async def __aexit__(self, *args):
                pass
            async def query(self, inputs):
                seen['input'] = [item async for item in inputs]
            async def receive_response(self):
                yield Result()
            async def interrupt(self):
                seen['interrupted'] = True
        sdk = types.SimpleNamespace(ClaudeSDKClient=Client,ClaudeAgentOptions=Options,
                                    PermissionResultAllow=Allow,PermissionResultDeny=Deny,ResultMessage=Result,HookMatcher=Options)
        screenshot = dict(mime_type='image/png',data_base64=base64.b64encode(b'\x89PNG\r\n\x1a\n').decode(),
                          captured_at=int(time.time()*1000),width=1,height=1)
        with patch.dict(sys.modules,{'claude_agent_sdk':sdk}), patch.dict(os.environ,{'ANTHROPIC_API_KEY':'synthetic-test-value'}):
            result = ClaudeBackend(search_domains=('wiki.example',))(validate_request(request(allow_search=True,screenshot=screenshot,game_name='Example Game')), threading.Event())
        self.assertEqual('No known location',result['answer'])
        options = seen['options']
        self.assertEqual(['WebSearch','WebFetch'],options['tools'])
        self.assertEqual([],options['allowed_tools'])
        self.assertEqual([],options['setting_sources'])
        self.assertTrue(options['strict_mcp_config'])
        self.assertEqual('image',seen['input'][0]['message']['content'][1]['type'])
        self.assertEqual('Example Game',json.loads(seen['input'][0]['message']['content'][0]['text'])['game_name'])
        hook = options['hooks']['PreToolUse'][0].hooks[0]
        decision = asyncio.run(hook({'tool_name':'Bash','tool_input':{}},None,None))
        self.assertEqual('deny',decision['hookSpecificOutput']['permissionDecision'])
        decision = asyncio.run(hook({'tool_name':'WebSearch','tool_input':{'query':'cave'}},None,None))
        self.assertEqual(['wiki.example'],decision['hookSpecificOutput']['updatedInput']['allowed_domains'])
        gate = options['can_use_tool']
        allowed = asyncio.run(gate('WebSearch',{'query':'cave','allowed_domains':['evil.example']},None))
        self.assertEqual(['wiki.example'],allowed.updated_input['allowed_domains'])
        self.assertIsInstance(asyncio.run(gate('Bash',{'command':'echo bad'},None)),Deny)
        self.assertIsInstance(asyncio.run(gate('WebFetch',{'url':'https://127.0.0.1/private'},None)),Deny)

    def test_capacity_and_active_limits_prevent_unbounded_agent_start(self):
        from server import AssistantService
        release = threading.Event()
        service = AssistantService(lambda r,stop: release.wait(2), max_active=1)
        try:
            service.submit(request())
            with self.assertRaises(ApiError) as caught:
                service.submit(request(request_id='r2'))
            self.assertEqual(429,caught.exception.status)
        finally:
            release.set()
    def test_cancelled_but_still_running_backend_keeps_capacity_slot(self):
        entered, release = threading.Event(), threading.Event()
        def backend(r,stop):
            entered.set()
            release.wait(2)
            return {'answer':'late','sources':[]}
        service = AssistantService(backend,max_active=1)
        try:
            service.submit(request())
            self.assertTrue(entered.wait(1))
            service.cancel('r1')
            with self.assertRaises(ApiError) as caught:
                service.submit(request(request_id='r2'))
            self.assertEqual(429,caught.exception.status)
        finally:
            release.set()


class StartupTests(unittest.TestCase):
    def test_missing_auth_token_rejects_real_cli_startup_without_api_call(self):
        import os
        import subprocess
        import sys
        from pathlib import Path
        env = {'SYSTEMROOT':os.environ.get('SYSTEMROOT','C:/Windows'),
               'ANTHROPIC_API_KEY':'synthetic-unused-test-value'}
        result = subprocess.run([sys.executable,str(Path(__file__).with_name('server.py'))],
                                env=env,capture_output=True,text=True,timeout=5)
        self.assertNotEqual(0,result.returncode)
        self.assertIn('DROIDDECK_ASSISTANT_TOKEN',result.stderr)
        self.assertNotIn('synthetic-unused-test-value',result.stderr)


class GameNameValidationTests(unittest.TestCase):
    def test_game_name_is_optional_and_bounded_text(self):
        self.assertEqual('Real title',validate_request(request(game_name='Real title'))['game_name'])
        validate_request(request())
        for bad in [None,42,'x'*501]:
            with self.assertRaises(ApiError):
                validate_request(request(game_name=bad))

class CancellationRegistrationRaceTests(unittest.TestCase):
    def test_cancel_before_registration_blocks_later_backend_start(self):
        from unittest.mock import patch
        validated, release = threading.Event(), threading.Event()
        calls, outcomes = [], []
        service = AssistantService(lambda r, stop: calls.append(r) or {'answer':'too late','sources':[]})
        real_validate = validate_request
        def gated_validate(value):
            result = real_validate(value)
            validated.set()
            if not release.wait(2):
                raise RuntimeError('test gate timed out')
            return result
        with patch('server.validate_request',side_effect=gated_validate):
            worker = threading.Thread(target=lambda: outcomes.append(service.submit(request(),wait=True)))
            worker.start()
            self.assertTrue(validated.wait(1))
            try:
                cancelled = service.cancel('r1')
                self.assertEqual('cancelled',cancelled['status'])
            finally:
                release.set()
                worker.join(2)
        self.assertFalse(worker.is_alive())
        self.assertEqual('cancelled',outcomes[0]['status'])
        self.assertEqual('steam:42',outcomes[0]['game_id'])
        self.assertEqual([],calls)
        self.assertEqual(outcomes[0],service.submit(request(),wait=True))
        with self.assertRaises(ApiError) as caught:
            service.submit(request(question='changed'))
        self.assertEqual(409,caught.exception.status)

    def test_unknown_cancellations_share_record_capacity_and_validate_ids(self):
        service = AssistantService(lambda r, stop: {},limit=1)
        self.assertEqual('cancelled',service.cancel('r1')['status'])
        service.context('c1','steam:42',1)
        self.assertEqual('cancelled',service.cancel('r1')['status'])
        with self.assertRaises(ApiError) as caught:
            service.cancel('r2')
        self.assertEqual(503,caught.exception.status)
        with self.assertRaises(ApiError) as caught:
            service.cancel('../invalid')
        self.assertEqual(400,caught.exception.status)

if __name__ == '__main__':
    unittest.main()
