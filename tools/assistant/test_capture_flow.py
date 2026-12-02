import threading
import unittest
import time
import base64
from server import AssistantService, ApiError


def request():
    return dict(request_id='capture-flow',game_id='steam:42',conversation_id='flow',permission_epoch=1,question='Where am I?')


def frame():
    return dict(game_id='steam:42',permission_epoch=1,mime_type='image/png',data_base64=base64.b64encode(b'\x89PNG\r\n\x1a\n').decode(),captured_at=int(time.time()*1000),width=1,height=1)


class CaptureFlowTests(unittest.TestCase):
    def test_screen_request_waits_for_explicit_upload_and_continues_same_question_once(self):
        seen=[]
        def backend(r,stop):
            seen.append(r.copy())
            return {'answer':'画面が必要','capture_reason':'現在の地域名を確認するため','sources':[]} if not r.get('screenshot') else {'answer':'北の入口','sources':[]}
        service=AssistantService(backend)
        first=service.submit(request(),wait=True)
        self.assertEqual('awaiting_capture',first['status'])
        self.assertEqual(1,len(seen))
        screenshot=frame()
        done=service.capture('capture-flow',screenshot,wait=True)
        self.assertEqual('completed',done['status'])
        self.assertEqual('北の入口',done['answer'])
        self.assertEqual(seen[0]['question'],seen[1]['question'])
        self.assertEqual(done,service.capture('capture-flow',screenshot,wait=True))
        changed={**screenshot, 'width':2}
        with self.assertRaises(ApiError): service.capture('capture-flow',changed,wait=True)
        self.assertEqual(2,len(seen))

    def test_revoke_or_cancel_prevents_requested_capture_upload(self):
        service=AssistantService(lambda r,s: {'answer':'画面が必要','capture_reason':'地域確認','sources':[]})
        service.submit(request(),wait=True)
        service.context('flow','steam:42',2)
        with self.assertRaises(ApiError): service.capture('capture-flow',frame())
        self.assertEqual('cancelled',service.get('capture-flow')['status'])

    def test_wrong_game_capture_cannot_resume_request(self):
        service=AssistantService(lambda r,s: {'answer':'画面が必要','capture_reason':'地域確認','sources':[]})
        service.submit(request(),wait=True)
        screenshot=frame(); screenshot['game_id']='steam:99'
        with self.assertRaises(ApiError): service.capture('capture-flow',screenshot)
        self.assertEqual('awaiting_capture',service.get('capture-flow')['status'])

class CaptureHttpTests(unittest.TestCase):
    def test_http_round_trip_resumes_request_and_rejects_capture_without_auth(self):
        import json
        from urllib.request import Request, urlopen
        from urllib.error import HTTPError
        from server import make_server
        service=AssistantService(lambda r,stop: {'answer':'入口','sources':[]} if r.get('screenshot') else {'answer':'確認','capture_reason':'地域確認','sources':[]})
        server=make_server('127.0.0.1',0,'offline-test-token-1234',service)
        thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
        base='http://127.0.0.1:'+str(server.server_port)
        headers={'Content-Type':'application/json','Authorization':'Bearer offline-test-token-1234'}
        try:
            with urlopen(Request(base+'/v1/chat',data=json.dumps(request()).encode(),headers=headers)) as reply:
                first=json.load(reply)
            self.assertEqual('awaiting_capture',first['status'])
            self.assertNotIn('answer',first)
            body=json.dumps({'screenshot':frame()}).encode()
            with self.assertRaises(HTTPError) as caught:
                urlopen(Request(base+'/v1/requests/capture-flow/capture',data=body,headers={'Content-Type':'application/json'}))
            self.assertEqual(401,caught.exception.code)
            with urlopen(Request(base+'/v1/requests/capture-flow/capture',data=body,headers=headers)) as reply:
                completed=json.load(reply)
            self.assertEqual('completed',completed['status'])
            self.assertEqual(first['request_id'],completed['request_id'])
            self.assertEqual('入口',completed['answer'])
            self.assertIsNone(service.records['capture-flow']['request'])
        finally:
            server.shutdown(); server.server_close(); thread.join(2)
