#!/usr/bin/env python3
"""Deterministic stdio fixture; never calls a model or reads project files."""
import json
import sys
import time
from pathlib import Path

def emit(value):
    data = json.dumps(value) + '\n'
    # Exercise fragmented reads, including a multibyte UTF-8 character.
    encoded = data.encode('utf-8')
    for offset in range(0, len(encoded), 3):
        sys.stdout.buffer.write(encoded[offset:offset + 3])
        sys.stdout.buffer.flush()

held = None
prompt_count = 0
def validate_exchange(text, resumed):
    """Opt-in controller assertions, isolated in the test's temporary project."""
    expectations = Path('fixture-expectation.json')
    if not expectations.exists():
        return {}
    expected = json.loads(expectations.read_text())
    assert text.split('\n\nUSER_REQUEST\n', 1)[1] == expected['request'], 'wrong question dispatched'
    history = []
    if '\nPREVIOUS_CONVERSATION_JSON\n' in text:
        history = json.loads(text.split('\nPREVIOUS_CONVERSATION_JSON\n', 1)[1].split('\n\nCURRENT_EDITOR_CONTEXT_JSON\n', 1)[0])['turns']
    assert [turn['user'] for turn in history] == expected['history'], 'incorrect retry history'
    assert not resumed, 'retry reused a native session containing the superseded answer'
    context = json.loads(text.split('CURRENT_EDITOR_CONTEXT_JSON\n', 1)[1].split('\n\nUSER_REQUEST\n', 1)[0])
    if 'files' in expected:
        assert context['files'] == expected['files'], 'retry reused old file contents'
    return expected
def validate_handoff(text):
    if not text.endswith('USER_REQUEST\nfixture-handoff-check'):
        return
    history = json.loads(text.split('\nPREVIOUS_CONVERSATION_JSON\n', 1)[1].split('\n\nCURRENT_EDITOR_CONTEXT_JSON\n', 1)[0])
    assert history['turns'] == [{'provider': 'Claude', 'model': 'sonnet', 'user': 'Earlier question', 'assistant': 'Earlier answer 🌍'}]
    context = json.loads(text.split('\nCURRENT_EDITOR_CONTEXT_JSON\n', 1)[1].split('\n\nUSER_REQUEST\n', 1)[0])
    assert context['files'][0]['text'] == 'fresh unsaved buffer'

if '--model' in sys.argv:
    assert sys.argv[sys.argv.index('--model') + 1] == 'fixture-model', 'model flag was not preserved'
if '-p' in sys.argv:
    text = sys.stdin.read()
    validate_handoff(text)
    expected = validate_exchange(text, '--resume' in sys.argv)
    answer = expected.get('answer', 'Claude fixture reply')
    emit({'type': 'system', 'session_id': 'fixture-session'})
    emit({'type': 'stream_event', 'event': {'delta': {'type': 'text_delta', 'text': answer}}})
    if expected.get('slow') or text.endswith('USER_REQUEST\nfixture-slow'):
        time.sleep(30)
    if expected.get('fail') or text.endswith('USER_REQUEST\nfixture-failure'):
        emit({'type': 'result', 'is_error': True, 'result': 'fixture failure'})
        sys.exit(1)
    emit({'type': 'result', 'is_error': False, 'session_id': 'fixture-session', 'result': answer})
    sys.exit(0)

for line in sys.stdin:
    request = json.loads(line)
    method = request.get('method')
    if method == 'initialize':
        emit({'id': request['id'], 'result': {'protocolVersion': 1, 'agentCapabilities': {}}})
    elif method == 'thread/start':
        assert request['params'].get('model', 'fixture-model') == 'fixture-model', 'model ID was not forwarded'
        emit({'id': request['id'], 'result': {'thread': {'id': 'thread-fixture'}}})
    elif method == 'model/list':
        assert request['params']['includeHidden'] is False
        page = request['params'].get('cursor')
        assert page in [None, 'page-2']
        model = 'fixture-first' if page is None else 'fixture-second'
        emit({'id': request['id'], 'result': {'data': [{'id': 'catalog-row', 'model': model, 'displayName': model.title()}], 'nextCursor': 'page-2' if page is None else None}})
    elif method == 'session/new':
        emit({'id': request['id'], 'result': {'sessionId': 'session-fixture', 'modes': {'availableModes': [{'id': 'plan'}]}}})
    elif method == 'session/set_mode':
        emit({'id': request['id'], 'result': {}})
    elif method == 'turn/start':
        validate_handoff(request['params']['input'][0]['text'])
        expected = validate_exchange(request['params']['input'][0]['text'], prompt_count > 0)
        prompt_count += 1
        emit({'id': request['id'], 'result': {'turn': {'id': 'turn-fixture'}}})
        emit({'method': 'item/agentMessage/delta', 'params': {'delta': expected.get('answer', 'Codex fixture reply')}})
        if expected.get('slow'):
            time.sleep(30)
        emit({'method': 'turn/completed', 'params': {'turn': {'id': 'turn-fixture', 'status': 'failed' if expected.get('fail') else 'completed', 'error': {'message': 'fixture failure'}}}})
    elif method == 'session/prompt':
        validate_handoff(request['params']['prompt'][0]['text'])
        expected = validate_exchange(request['params']['prompt'][0]['text'], prompt_count > 0)
        prompt_count += 1
        emit({'method': 'session/update', 'params': {'sessionId': 'session-fixture', 'update': {'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': expected.get('answer', 'Copilot fixture reply')}}}})
        if expected.get('slow'):
            time.sleep(30)
        emit({'id': request['id'], 'error': {'code': -32000, 'message': 'fixture failure'}} if expected.get('fail') else {'id': request['id'], 'result': {'stopReason': 'end_turn'}})
    elif method == 'echo':
        emit({'id': request['id'], 'result': request['params']})
    elif method == 'hold':
        held = request
    elif method == 'release':
        emit({'id': request['id'], 'result': {'order': 2}})
        if held:
            emit({'id': held['id'], 'result': {'order': 1}})
    elif method == 'permission':
        held = request
        emit({'jsonrpc': '2.0', 'id': 'agent-approval', 'method': 'session/request_permission', 'params': {}})
    elif request.get('id') == 'agent-approval':
        emit({'id': held['id'], 'result': request.get('result', {})})
    elif method == 'fail':
        emit({'id': request['id'], 'error': {'code': -32000, 'message': 'fixture failure'}})
    elif method == 'exit':
        sys.exit(3)
