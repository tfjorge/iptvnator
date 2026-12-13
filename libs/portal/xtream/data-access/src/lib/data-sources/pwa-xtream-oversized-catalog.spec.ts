import { TestBed } from '@angular/core/testing';
import { ParentalLockService, PlaylistsService } from '@iptvnator/services';
import { of } from 'rxjs';
import {
    XtreamApiService,
    XtreamCredentials,
} from '../services/xtream-api.service';
import { PwaXtreamDataSource } from './pwa-xtream-data-source';

const credentials: XtreamCredentials = {
    serverUrl: 'http://provider.example',
    username: 'demo',
    password: 'secret',
};

const failure = (code: string) => Object.assign(new Error(code), { code });

describe('PwaXtreamDataSource oversized catalog', () => {
    let dataSource: PwaXtreamDataSource;
    let getStreams: jest.Mock;
    let getCategories: jest.Mock;

    /** A provider whose unfiltered catalog is over the response limit. */
    function oversized(
        code: string,
        byCategory: Record<string, Record<string, unknown>[]>
    ): void {
        getCategories.mockResolvedValue(
            Object.keys(byCategory).map((id) => ({
                category_id: id,
                category_name: `Synthetic ${id}`,
            }))
        );
        getStreams.mockImplementation(async (_credentials, _type, options) => {
            if (options?.categoryId === undefined) throw failure(code);
            return byCategory[String(options.categoryId)];
        });
    }

    beforeEach(() => {
        localStorage.clear();
        getStreams = jest.fn();
        getCategories = jest.fn();
        TestBed.configureTestingModule({
            providers: [
                PwaXtreamDataSource,
                {
                    provide: XtreamApiService,
                    useValue: { getStreams, getCategories },
                },
                {
                    provide: ParentalLockService,
                    useValue: {
                        active: () => false,
                        lockedXtreamIds: () => [],
                        withholdsEverything: () => false,
                    },
                },
                {
                    provide: PlaylistsService,
                    useValue: { getPlaylistById: () => of(undefined) },
                },
            ],
        });
        dataSource = TestBed.inject(PwaXtreamDataSource);
    });

    it('loads movies category by category and lists each one once', async () => {
        oversized('ERR_RESPONSE_TOO_LARGE', {
            '7': [{ stream_id: 1, name: 'Synthetic one', category_id: '7' }],
            '8': [
                { stream_id: 1, name: 'Synthetic one', category_id: '8' },
                { stream_id: 2, name: 'Synthetic two', category_id: '8' },
            ],
        });
        const onTotal = jest.fn();
        const onProgress = jest.fn();

        const movies = await dataSource.getContent(
            'playlist',
            credentials,
            'movie',
            onProgress,
            onTotal
        );

        expect(movies.map((movie) => movie.name)).toEqual([
            'Synthetic one',
            'Synthetic two',
        ]);
        expect(getCategories).toHaveBeenCalledWith(credentials, 'vod', {});
        expect(onTotal).toHaveBeenCalledWith(2);
        expect(onProgress).toHaveBeenCalledWith(2);
    });

    it('loads series the same way behind a hosted server limit', async () => {
        oversized('PROVIDER_RESPONSE_TOO_LARGE', {
            '3': [{ series_id: 10, name: 'Synthetic show', category_id: '3' }],
        });

        const series = await dataSource.getContent(
            'playlist',
            credentials,
            'series'
        );

        expect(series).toHaveLength(1);
        expect(getCategories).toHaveBeenCalledWith(credentials, 'series', {});
    });

    it('keeps any other failure', async () => {
        getStreams.mockRejectedValue(failure('ECONNRESET'));

        await expect(
            dataSource.getContent('playlist', credentials, 'movie')
        ).rejects.toThrow('ECONNRESET');
        expect(getCategories).not.toHaveBeenCalled();
    });

    it('keeps an oversized live catalog failing', async () => {
        getStreams.mockRejectedValue(failure('ERR_RESPONSE_TOO_LARGE'));

        await expect(
            dataSource.getContent('playlist', credentials, 'live')
        ).rejects.toThrow('ERR_RESPONSE_TOO_LARGE');
        expect(getCategories).not.toHaveBeenCalled();
    });

    it('does not cache a partial catalog when a category fails', async () => {
        oversized('ERR_RESPONSE_TOO_LARGE', { '7': [], '8': [] });
        const load = getStreams.getMockImplementation();
        getStreams.mockImplementation(async (...args) => {
            if (args[2]?.categoryId === '8') throw failure('ECONNRESET');
            return load?.(...args);
        });

        await expect(
            dataSource.getContent('playlist', credentials, 'movie')
        ).rejects.toThrow('ECONNRESET');
        expect(await dataSource.hasContent('playlist', 'movie')).toBe(false);
    });

    it('reports the size failure when there are no categories', async () => {
        oversized('ERR_RESPONSE_TOO_LARGE', {});

        await expect(
            dataSource.getContent('playlist', credentials, 'movie')
        ).rejects.toThrow('ERR_RESPONSE_TOO_LARGE');
    });

    it('stops requesting categories once cancelled', async () => {
        const controller = new AbortController();
        oversized('ERR_RESPONSE_TOO_LARGE', { '7': [], '8': [] });
        const load = getStreams.getMockImplementation();
        getStreams.mockImplementation(async (...args) => {
            if (args[2]?.categoryId === '7') controller.abort();
            return load?.(...args);
        });

        await expect(
            dataSource.getContent(
                'playlist',
                credentials,
                'movie',
                undefined,
                undefined,
                { signal: controller.signal }
            )
        ).rejects.toThrow();
        expect(getStreams).toHaveBeenCalledTimes(2);
    });
});
