"""使用独立临时目录和本地模拟模型验证完整 HTTP 链路。"""
import json
import os
import subprocess
import tempfile
import threading
import time
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        req = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if self.path == '/v1/embeddings':
            rows = [{'index': i, 'embedding': [1, 0] if '积压' in text or 'backlog' in text
                     else [0, 1]} for i, text in enumerate(req['input'])]
            result = {'data': rows[::-1]}
        elif self.path == '/v1/chat/completions':
            payload = json.loads(req['messages'][1]['content'])
            assert payload['sources']
            reply = '核对速率 [1]' if payload['question'] == 'backlog' else '不可信 [90]'
            result = {'choices': [{'message': {'content': reply}}]}
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps(result).encode())


def call(method, path, text='', status=200):
    conn = HTTPConnection('127.0.0.1', 18787, timeout=5)
    try:
        conn.request(method, quote(path), text.encode(), {'X-Runbook': '1'})
        res = conn.getresponse()
        data = res.read()
        assert res.status == status, (res.status, data)
        return json.loads(data) if path != '/' else data.decode()
    finally:
        conn.close()


@contextmanager
def run(directory, url=''):
    env = dict(os.environ, DATA_DIR=directory, BIND='127.0.0.1', PORT='18787',
               MODEL_KEY='', CHAT_MODEL='mock' if url else '', MODEL_URL=url,
               EMBED_MODEL='mock' if url else '', MIN_COSINE='0.65')
    process = subprocess.Popen(['java', '-cp', 'out', 'Main'], env=env)
    try:
        for _ in range(100):
            assert process.poll() is None
            try:
                call('GET', '/docs')
                break
            except OSError:
                time.sleep(.05)
        else:
            raise TimeoutError()
        yield
    finally:
        process.terminate()
        process.wait(timeout=10)


def ask(text):
    return call('POST', '/ask', text)


with tempfile.TemporaryDirectory() as folder:
    with run(folder):
        assert 'Runbook' in call('GET', '/')
        cases = {'网关发布后 502': 'GW-17', '限流 429': 'GW-21', '订单重复消费': 'MQ-08',
                 '消息积压': 'MQ-11', '连接池耗尽': 'DB-03', '缓存雪崩': 'KV-05'}
        for question, code in cases.items():
            assert code in ask(question)['sources'][0]['text'], question
        print('Top-1: 6/6')
        for unknown in ['怎么做蛋糕', '网关发布后 503']:
            assert not ask(unknown)['sources']
        call('PUT', '/docs/../unsafe.md', 'X', 400)
        call('DELETE', '/docs/orders.md', status=400)
        call('PUT', '/docs/test.md', 'X'*65537, 400)
        call('PUT', '/docs/演练.md', '# 演练\n"canary" \\deploy')
        assert ask('canary')['sources'][0]['line'] == 2
    with run(folder):
        assert '"canary"' in ask('canary')['answer']
        call('PUT', '/docs/演练.md', 'rollback')
        assert not ask('canary')['sources']
        assert ask('rollback')['sources']
        call('DELETE', '/docs/演练.md')
        assert not ask('rollback')['sources']
    with ThreadingHTTPServer(('127.0.0.1', 0), Model) as model:
        threading.Thread(target=model.serve_forever, daemon=True).start()
        with run(folder, f'http://127.0.0.1:{model.server_port}/v1'):
            result = ask('backlog')
            assert 'MQ-11' in result['sources'][0]['text']
            assert result['answer'] == '核对速率 [1]'
            assert '回退' in ask('消息积压')['mode']
            assert not ask('网关发布后 503')['sources']
        model.shutdown()
print('PASS')
