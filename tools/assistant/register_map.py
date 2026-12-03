"""Register operator-provided original game maps without downloading images."""
import argparse
import json
from pathlib import Path
from server import identifier, https_url, require, ApiError


def validate_catalog(catalog):
    require(isinstance(catalog, dict), 'invalid_catalog')
    for map_id, original in catalog.items():
        identifier(map_id)
        require(isinstance(original, dict), 'invalid_map')
        identifier(original.get('game_id'))
        original['image_url'] = https_url(original.get('image_url'))
        original['source_url'] = https_url(original.get('source_url'))
        require(isinstance(original.get('title'), str) and 0 < len(original['title']) <= 300, 'invalid_title')
        require(all(type(original.get(k)) is int and 0 < original[k] <= 32768 for k in ('width','height')), 'invalid_dimensions')
        if 'region' in original:
            require(isinstance(original['region'], str) and 0 < len(original['region']) <= 300, 'invalid_region')
    return catalog


def register(path, map_id, original):
    catalog = json.loads(path.read_text(encoding='utf-8-sig')) if path.exists() else {}
    require(map_id not in catalog, 'map_id_already_registered', 409)
    catalog[map_id] = original
    validate_catalog(catalog)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('w', encoding='utf-8') as stream:
        json.dump(catalog, stream, ensure_ascii=False, indent=2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--catalog', type=Path, required=True)
    parser.add_argument('--map-id', required=True)
    parser.add_argument('--game-id', required=True)
    parser.add_argument('--region', required=True)
    parser.add_argument('--title', required=True)
    parser.add_argument('--image-url', required=True)
    parser.add_argument('--source-url', required=True)
    parser.add_argument('--width', type=int, required=True)
    parser.add_argument('--height', type=int, required=True)
    parser.add_argument('--rights-confirmed', action='store_true', help='Confirm permission to use and send this original map URL')
    args = parser.parse_args()
    if not args.rights_confirmed:
        parser.error('元地図を利用・参照する権利と出典を確認してから --rights-confirmed を指定する')
    try:
        register(args.catalog, args.map_id, {key:getattr(args, key) for key in ('game_id','region','title','image_url','source_url','width','height')})
    except (ValueError, OSError, ApiError) as error:
        parser.error(str(error))
    print('地図を登録した。サーバーを --maps でこのカタログを指定して再起動する。画像は取得していない。')


if __name__ == '__main__':
    main()
