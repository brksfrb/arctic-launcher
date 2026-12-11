"""Check every built mod's badge resources, including the standalone modern client pack.

Run after mod/build.py. Uses only Python's standard library.
"""
import json
import zipfile
from pathlib import Path

MOD = Path(__file__).resolve().parents[1]
ASSETS = MOD / 'core/src/main/resources'
# Minecraft version.json resource formats, checked against the supported target jars.
OLD_FORMATS = {
    '1.16.5': 6, '1.17.1': 7, '1.18.2': 8, '1.19.2': 9, '1.19.3': 12,
    '1.19.4': 13, '1.20.1': 15, '1.20.2': 18, '1.20.4': 22, '1.20.6': 32,
    '1.21.1': 34, '1.21.3': 42, '1.21.4': 46, '1.21.5': 55,
}


def check(path, version):
    with zipfile.ZipFile(path) as jar:
        names = set(jar.namelist())
        modern_font = version != 'forge-1.8.9' and tuple(map(int, version.split('.'))) >= (1, 16)
        prefix = 'resourcepacks/client/'
        assert (prefix + 'pack.mcmeta' in names) == modern_font, (path, 'required client pack missing or unexpected')
        if modern_font:
            mixins = json.loads(jar.read('arctic.mixins.json'))['client']
            expected_mixin = 'PackRepositoryMixin' if version.startswith('26.') else 'EffectsPackMixin'
            assert expected_mixin in mixins, (path, 'client pack not registered')
        if version in OLD_FORMATS:
            metadata = json.loads(jar.read(prefix + 'pack.mcmeta'))['pack']
            assert metadata['pack_format'] == OLD_FORMATS[version], (path, metadata)
            assert not any(n.startswith(prefix + 'assets/arctic/' + folder) for n in names
                           for folder in ('post_effect/', 'shaders/')), (path, 'new effects leaked into old client')
        # Legacy draws badge*.png directly; modern versions use the bitmap fonts.
        for picture in sorted((ASSETS / 'assets/arctic').glob('badge*.png')):
            name = picture.stem
            asset = f'assets/arctic/{name}.png'
            assert jar.read(asset) == (ASSETS / asset).read_bytes(), (path, asset)
            font = f'assets/arctic/font/{name}.json'
            assert jar.read(font) == (ASSETS / font).read_bytes(), (path, font)
            prefixes = ['']
            # These versions register a required client pack without depending on Fabric API.
            if modern_font:
                prefixes.append('resourcepacks/client/')
            for prefix in prefixes:
                assert jar.read(prefix + font) == jar.read(font), (path, prefix + font)
                for provider in json.loads(jar.read(font))['providers']:
                    if provider['type'] == 'bitmap':
                        namespace, picture = provider['file'].split(':')
                        texture = f'assets/{namespace}/textures/{picture}'
                        assert jar.read(prefix + texture) == (ASSETS / texture).read_bytes(), (path, prefix + texture)
    print('PASS', path.name)


def main():
    targets = json.loads((MOD / 'targets.json').read_text())
    jars = [(MOD / 'dist' / f'arctic-mod-{target["build"]}.jar', target['build']) for target in targets]
    jars.append((MOD / 'dist/arctic-forge-1.8.9.jar', 'forge-1.8.9'))
    for jar, version in jars:
        assert jar.exists(), f'Build all targets and Forge first: missing {jar}'
        check(jar, version)
    print(f'All {len(jars)} jars have current badge assets in every applicable resource path')


if __name__ == '__main__':
    main()
