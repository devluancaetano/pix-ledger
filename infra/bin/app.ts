#!/usr/bin/env node
import * as fs from 'node:fs';
import * as path from 'node:path';
import * as cdk from 'aws-cdk-lib';
import { LedgerStack } from '../lib/ledger-stack';

const ledgerJarPath = path.join(__dirname, '../../services/ledger-java/target/ledger.jar');
if (!fs.existsSync(ledgerJarPath)) {
  throw new Error(`Java artifact not found at ${ledgerJarPath}. Run "mvn -f services/ledger-java package" first.`);
}

const app = new cdk.App();
new LedgerStack(app, 'PixLedger', {
  ledgerJarPath,
  // Optional: cdk deploy -c alertEmail=you@example.com
  alertEmail: app.node.tryGetContext('alertEmail'),
  env: { account: process.env.CDK_DEFAULT_ACCOUNT, region: process.env.CDK_DEFAULT_REGION },
});
cdk.Tags.of(app).add('project', 'pix-ledger');
