import asyncio
import os
import sys
import threading
import types
import unittest
from unittest.mock import patch
from server import AssistantService, ClaudeBackend, validate_request
from test_capture_flow import request, frame


class CancelledImageBoundaryTests(unittest.TestCase):
    def run_backend(self, stage):
        stop = threading.Event()
        seen = dict(created=0, queries=0, messages=[])
        class Options:
            def __init__(self, **kwargs): pass
        class Result: pass
        class Client:
            def __init__(self, options): seen['created'] += 1
            async def __aenter__(self):
                if stage == 'connect': stop.set()
                return self
            async def __aexit__(self, *args): pass
            async def query(self, inputs):
                seen['queries'] += 1
                if stage == 'consume': stop.set()
                async for item in inputs: seen['messages'].append(item)
            async def receive_response(self):
                if False: yield Result()
            async def interrupt(self): pass
        sdk = types.SimpleNamespace(ClaudeSDKClient=Client,ClaudeAgentOptions=Options,
            PermissionResultAllow=Options,PermissionResultDeny=Options,ResultMessage=Result,HookMatcher=Options)
        if stage == 'before': stop.set()
        with patch.dict(sys.modules,{'claude_agent_sdk':sdk}), patch.dict(os.environ,{'ANTHROPIC_API_KEY':'unused-offline-test'}):
            with self.assertRaises(RuntimeError):
                asyncio.run(ClaudeBackend().run(validate_request({**request(),'screenshot':frame()}),stop))
        return seen

    def test_prior_cancellation_never_starts_sdk_or_submits_image(self):
        seen=self.run_backend('before')
        self.assertEqual(0,seen['created'])
        self.assertEqual(0,seen['queries'])
        self.assertEqual([],seen['messages'])

    def test_revocation_during_sdk_connect_prevents_query(self):
        seen=self.run_backend('connect')
        self.assertEqual(1,seen['created'])
        self.assertEqual(0,seen['queries'])
        self.assertEqual([],seen['messages'])

    def test_revocation_before_async_input_is_read_prevents_image_yield(self):
        seen=self.run_backend('consume')
        self.assertEqual(1,seen['queries'])
        self.assertEqual([],seen['messages'])

    def test_cancelled_worker_never_enters_backend(self):
        calls=[]
        service=AssistantService(lambda r,stop: calls.append(r) or {'answer':'late','sources':[]})
        stop=threading.Event(); stop.set()
        record=dict(request=validate_request(request()),stop=stop,done=threading.Event(),executing=True,response={'status':'cancelled'})
        service._run(record)
        self.assertEqual([],calls)
        self.assertIsNone(record['request'])
        self.assertTrue(record['done'].is_set())
