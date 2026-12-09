import unittest
from datetime import datetime, timezone
from miru.aws_backend import AWSStore, build_collectors
from miru.core import DemoCollector

class FakeCloudWatch:
    def get_metric_statistics(self, **kwargs):
        assert kwargs['Namespace']=='AWS/EC2'
        return {'Datapoints':[{'Timestamp':datetime.now(timezone.utc),'Average':81,'Unit':'Percent'}]}

class FakeTable:
    def __init__(self): self.items={}
    def batch_writer(self, **kwargs): return self
    def __enter__(self): return self
    def __exit__(self,*args): pass
    def put_item(self, Item): self.items[(Item['pk'],Item['sk'])]=Item
    def get_item(self,Key): return {'Item':self.items.get((Key['pk'],Key['sk']))}

class AWSTests(unittest.TestCase):
    def test_native_cloudwatch(self):
        c=build_collectors({'CLOUDWATCH':{'enabled':True,'metrics':[{'namespace':'AWS/EC2','name':'CPUUtilization','resource':'demo','warning_above':70}]}},FakeCloudWatch())[0]
        s=c.collect()[0]; self.assertEqual(s.value,81); self.assertEqual(s.status,'warning')
    def test_store_deduplicates_identity_and_separates_mode(self):
        table=FakeTable(); demo=AWSStore(table,'demo'); signals=DemoCollector().collect(); demo.ingest(signals); demo.ingest(signals)
        self.assertEqual(len(table.items),len(signals)); AWSStore(table,'live').ingest(signals); self.assertEqual(len(table.items),2*len(signals))
        demo.record_status([{'state':'ok'}]); self.assertEqual(demo.status(),[{'state':'ok'}])


class FakeS3:
    def __init__(self): self.calls=[]
    def put_object(self, **kw): self.calls.append(kw)


class SnapshotTests(unittest.TestCase):
    def test_snapshot_is_sanitized_and_publishable(self):
        import json
        from dataclasses import asdict
        from miru.aws_backend import build_snapshot, publish_snapshot
        signals=[dict(asdict(s), token='secret', host='10.0.0.5') for s in DemoCollector().collect()]
        statuses=[{'source':'DemoCollector','state':'error','count':0,'checked_at':'t','error_type':'ConnectionError'}]
        snap=build_snapshot(signals,statuses,'demo')
        self.assertEqual(len(snap['signals']),len(signals))
        self.assertNotIn('token',snap['signals'][0]); self.assertNotIn('host',snap['signals'][0])
        self.assertNotIn('error_type',snap['collectors'][0])
        s3=FakeS3(); publish_snapshot(s3,'b','lab/data/miru.json',snap)
        call=s3.calls[0]; self.assertEqual(call['ContentType'],'application/json')
        self.assertEqual(json.loads(call['Body'])['mode'],'demo')
    def test_snapshot_refuses_live_mode(self):
        from miru.aws_backend import build_snapshot
        with self.assertRaises(ValueError): build_snapshot([],[], 'live')


class CollectHandlerSnapshotTests(unittest.TestCase):
    def test_collect_publishes_snapshot_without_reading_the_table(self):
        import json, os, sys, types
        from unittest import mock
        import miru.aws_backend as backend
        s3 = FakeS3()
        fake_boto3 = types.SimpleNamespace(client=lambda name: s3)
        table = FakeTable()  # has no query(): reading back would raise
        env = {'MIRU_MODE': 'demo', 'SNAPSHOT_BUCKET': 'site-bucket', 'SNAPSHOT_KEY': 'lab/data/miru.json'}
        with mock.patch.dict(os.environ, env), mock.patch.dict(sys.modules, {'boto3': fake_boto3}), \
             mock.patch.object(backend, '_table', lambda: table):
            result = backend.collect_handler({}, None)
        self.assertEqual(result['collectors'][0]['state'], 'ok')
        self.assertEqual(len(s3.calls), 1)
        body = json.loads(s3.calls[0]['Body'])
        self.assertEqual(s3.calls[0]['Bucket'], 'site-bucket')
        self.assertEqual(len(body['signals']), 13)
