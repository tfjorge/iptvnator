import type {
    XtreamLiveStream,
    XtreamSerieItem,
    XtreamVodStream,
} from '@iptvnator/shared/interfaces';
import type {
    StreamType,
    XtreamApiService,
    XtreamCredentials,
} from '../services/xtream-api.service';

type CatalogApi = Pick<XtreamApiService, 'getStreams' | 'getCategories'>;
type CatalogRows = XtreamLiveStream[] | XtreamVodStream[] | XtreamSerieItem[];

/** Response limit of a hosted server, then of the Android shell. */
const TOO_LARGE_CODES = new Set([
    'PROVIDER_RESPONSE_TOO_LARGE',
    'ERR_RESPONSE_TOO_LARGE',
]);

/**
 * Reads one catalog in a single request. A movie or series catalog over the
 * response limit is read one category at a time instead. Every category must
 * load: a partial catalog would be cached as the whole one.
 */
export async function fetchPwaCatalog(
    api: CatalogApi,
    credentials: XtreamCredentials,
    type: StreamType,
    signal?: AbortSignal
): Promise<CatalogRows> {
    try {
        return await api.getStreams(
            credentials,
            type,
            ...(signal ? ([{ signal }] as const) : [])
        );
    } catch (error) {
        const code = (error as { code?: string } | null)?.code;
        if (type === 'live' || !code || !TOO_LARGE_CODES.has(code)) {
            throw error;
        }

        const categories = await api.getCategories(
            credentials,
            type === 'movie' ? 'vod' : type,
            { signal }
        );
        if (categories.length === 0) throw error;

        // An item filed under several categories is listed once.
        const rows = new Map<unknown, XtreamVodStream | XtreamSerieItem>();
        // One request at a time: accounts often allow a single connection.
        for (const { category_id } of categories) {
            signal?.throwIfAborted();
            const page = (await api.getStreams(credentials, type, {
                signal,
                categoryId: category_id,
            })) as (XtreamVodStream | XtreamSerieItem)[];
            for (const row of page) {
                const id = 'series_id' in row ? row.series_id : row.stream_id;
                if (!rows.has(id)) rows.set(id, row);
            }
        }
        return [...rows.values()] as CatalogRows;
    }
}
