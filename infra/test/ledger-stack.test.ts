import { test } from 'node:test';
import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import * as cdk from 'aws-cdk-lib';
import { Match, Template } from 'aws-cdk-lib/assertions';
import { LedgerStack } from '../lib/ledger-stack';

function synth(alertEmail?: string): Template {
  // A placeholder file stands in for the Maven artifact so the test does not need Java.
  const jar = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'ledger-')), 'ledger.jar');
  fs.writeFileSync(jar, 'placeholder');
  const app = new cdk.App();
  return Template.fromStack(new LedgerStack(app, 'Test', { ledgerJarPath: jar, alertEmail }));
}

test('ledger table streams new images and expires idempotency keys', () => {
  synth().hasResourceProperties('AWS::DynamoDB::Table', {
    BillingMode: 'PAY_PER_REQUEST',
    StreamSpecification: { StreamViewType: 'NEW_IMAGE' },
    TimeToLiveSpecification: { AttributeName: 'ttl', Enabled: true },
  });
});

test('Java function uses SnapStart and the API calls its alias', () => {
  const t = synth();
  t.hasResourceProperties('AWS::Lambda::Function', {
    Runtime: 'java21',
    SnapStart: { ApplyOn: 'PublishedVersions' },
  });
  t.hasResourceProperties('AWS::Lambda::Alias', { Name: 'live' });
});

test('risk function only receives inserted transfers', () => {
  synth().hasResourceProperties('AWS::Lambda::EventSourceMapping', {
    FunctionResponseTypes: ['ReportBatchItemFailures'],
    FilterCriteria: {
      Filters: [{ Pattern: Match.stringLikeRegexp('TRANSFER') }],
    },
  });
});

test('API is throttled and transfers require an Idempotency-Key header', () => {
  const t = synth();
  t.hasResourceProperties('AWS::ApiGateway::Stage', {
    MethodSettings: Match.arrayWith([Match.objectLike({ ThrottlingRateLimit: 10, ThrottlingBurstLimit: 20 })]),
  });
  t.hasResourceProperties('AWS::ApiGateway::Method', {
    HttpMethod: 'POST',
    AuthorizationType: 'COGNITO_USER_POOLS',
    RequestParameters: { 'method.request.header.Idempotency-Key': true },
  });
});

test('budget alarm exists only when an e-mail is given', () => {
  synth().resourceCountIs('AWS::Budgets::Budget', 0);
  synth('me@example.com').resourceCountIs('AWS::Budgets::Budget', 1);
});
