import { defineWorkersConfig, readD1Migrations } from '@cloudflare/vitest-pool-workers/config';

export default defineWorkersConfig(async ({ mode }) => {
 const migrations = await readD1Migrations('./migrations');
 const benchmark = mode === 'sync-bench';
 return {
	test: {
		// Restoring the large D1 snapshot can disconnect the Workers test pool.
		// Only the dedicated benchmark uses its own explicit reset between scenarios.
		...(benchmark && { include: ['test/sync-transport.bench.spec.js'] }),
		poolOptions: {
			workers: {
				isolatedStorage: !benchmark,
				wrangler: { configPath: './wrangler-test.toml' },
				// Isolated local bucket; never bind a remote production R2 bucket.
				miniflare: { r2Buckets: ['r2'], bindings: { TEST_MIGRATIONS: migrations } },
			},
		},
	},
 };
});
