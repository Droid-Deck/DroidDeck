import unittest
from server import ApiError, https_url
from register_map import validate_catalog


class PublicMapUrlTests(unittest.TestCase):
    def test_loopback_private_suffix_and_legacy_ip_aliases_are_rejected(self):
        for host in ('localhost.','foo.local.','foo.internal.','child.localhost.','127.1','0x7f.1','0x7f.0x0.0x0.0x1','0177.0.0.1','2130706433','127.0.0.1.'):
            with self.subTest(host=host):
                with self.assertRaises(ApiError): https_url('https://'+host+'/map.png')
                with self.assertRaises(ApiError):
                    validate_catalog({'map':dict(game_id='steam:42',title='Map',image_url='https://'+host+'/map.png',source_url='https://publisher.example/maps',width=1,height=1)})

    def test_valid_public_hosts_are_canonicalized_without_fetching(self):
        self.assertEqual('https://publisher.example/map.png',https_url('https://PUBLISHER.EXAMPLE./map.png'))
        self.assertEqual('https://xn--bcher-kva.example/map.png',https_url('https://bücher.example/map.png'))
        self.assertEqual('https://8.8.8.8/map.png',https_url('https://8.8.8.8/map.png'))
        for host in ('bad_label.example','-bad.example','bad-.example','example..org'):
            with self.subTest(host=host):
                with self.assertRaises(ApiError): https_url('https://'+host+'/map.png')
