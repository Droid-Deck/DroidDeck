import tempfile
import unittest
from pathlib import Path
from register_map import register, validate_catalog
from server import ApiError


class MapRegistrationTests(unittest.TestCase):
    def test_registers_game_region_and_original_without_network_access(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'maps.json'
            original=dict(game_id='steam:42',region='north',title='North v1',image_url='https://publisher.example/map.png',source_url='https://publisher.example/map',width=2000,height=1000)
            register(path,'north-map',original)
            import json
            stored=validate_catalog(json.loads(path.read_text(encoding='utf-8')))
            self.assertEqual(original,stored['north-map'])
            with self.assertRaises(ApiError): register(path,'north-map',original)
            self.assertEqual(original,json.loads(path.read_text(encoding='utf-8'))['north-map'])

    def test_empty_catalog_is_valid_but_unknown_or_unsafe_original_rejected(self):
        self.assertEqual({},validate_catalog({}))
        with self.assertRaises(ApiError):
            validate_catalog({'bad':dict(game_id='steam:42',title='Map',image_url='http://localhost/map',source_url='https://publisher.example',width=1,height=1)})
